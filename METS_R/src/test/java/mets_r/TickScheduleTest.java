package mets_r;

import static mets_r.ContextCreator.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import mets_r.data.output.DataCollectionContext;
import mets_r.data.output.DataCollector;
import mets_r.facility.CityContext;
import mets_r.facility.LaneAccessControl;

/** Exercise the production clock and phases without opening a network, scenario or output files. */
@Timeout(15)
@Isolated
class TickScheduleTest {
	private final boolean synchronizedMode = GlobalVariables.SYNCHRONIZED;
	private final int stopTime = GlobalVariables.SIMULATION_STOP_TIME;
	private final int startingTick = getCurrentTick();
	private final long completed = completedTickCount;

	@AfterEach
	void restoreClock() {
		GlobalVariables.SYNCHRONIZED = synchronizedMode;
		GlobalVariables.SIMULATION_STOP_TIME = stopTime;
		rebaseClock(startingTick, false);
		completedTickCount = completed;
	}

	@Test
	void resetBootstrapsOnceAndRestoreResumesAfterTheSavedTick() {
		GlobalVariables.SYNCHRONIZED = false;
		int stop = 18000;
		GlobalVariables.SIMULATION_STOP_TIME = stop;
		// A checkpoint at the stop tick is already finished. Rewind and approach it again.
		rebaseClock(stop, false);
		assertFalse(advanceClock());
		rebaseClock(stop - 2, false);
		for (int tick = stop - 1; tick <= stop; tick++) {
			assertTrue(advanceClock());
			assertEquals(tick, getCurrentTick());
		}
		assertTrue(isStopDue());
		assertFalse(advanceClock());

		GlobalVariables.SYNCHRONIZED = true;
		assertFalse(isStopDue());
		assertTrue(advanceClock());
		assertEquals(stop + 1, getCurrentTick());

		GlobalVariables.SYNCHRONIZED = false;
		rebaseClock(0, true);
		assertTrue(advanceClock());
		assertEquals(0, getCurrentTick());
		assertTrue(advanceClock());
		assertEquals(1, getCurrentTick());
	}

	@Test
	void serialBatchesDropRemovedFacilitiesAndPreserveTwoPassOrdering() {
		rebaseClock(4, false);
		var batch = new TickSchedule.SerialBatch<>(List.of("meta", "a", "b"));
		batch.add("c");
		batch.add("d");
		batch.remove("meta");
		assertEquals(List.of("a1", "b1", "a2", "b2"), batchEvents(batch, 4));
		assertEquals(List.of("a1", "b1", "a2", "b2", "c1", "c2", "d1", "d2"), batchEvents(batch, 5));
		batch.remove("a");
		batch.remove("d");
		assertEquals(List.of("b1", "b2", "c1", "c2"), batchEvents(batch, 6));
	}

	private static List<String> batchEvents(TickSchedule.SerialBatch<String> batch, int tick) {
		List<String> events = new ArrayList<>();
		batch.step(tick, id -> events.add(id + "1"), id -> events.add(id + "2"));
		return events;
	}

	@Test
	void gateAcceptsControlsWithoutAdvancingAndRespectsAbsoluteTargets() throws Exception {
		GlobalVariables.SYNCHRONIZED = true;
		rebaseClock(5, false);
		ContextCreator simulation = new ContextCreator();
		var task = new FutureTask<Void>(() -> {
			for (int step = 0; step < 2; step++) {
				simulation.waitForNextStepCommand();
				assertTrue(advanceClock());
			}
			simulation.waitForNextStepCommand();
			return null;
		});
		Thread owner = Thread.ofPlatform().daemon().start(task);
		try {
			assertTrue(awaitStepTarget(5, 3000));
			assertEquals(5, runAtStepBoundary(ContextCreator::getCurrentTick));
			assertFalse(setNextStepCommand(4, 2).accepted);
			assertEquals(7, setNextStepCommand(5, 2).targetTick);
			assertTrue(awaitStepTarget(7, 3000));
			assertEquals(7, getCurrentTick());
			assertFalse(task.isDone());
			runAtStepBoundary(() -> {
				rebaseClock(3, false);
				return null;
			});
			assertFalse(awaitStepTarget(7, 10), "a restored gate must forget its old deadline");
			assertTrue(setNextStepCommand(3, 1).accepted);
			task.get(3, TimeUnit.SECONDS);
			assertEquals(completed + 3, completedTickCount);
		} finally {
			owner.interrupt();
			owner.join(1000);
		}
	}

	@Test
	void initialRefreshPrecedesAgentsAndMovementStartsOnTickOne() {
		List<String> phases = new ArrayList<>();
		var originalCity = cityContext;
		var originalScheduler = tscheduler;
		var originalCollector = dataCollector;
		var originalData = dataContext;
		boolean parallel = GlobalVariables.MULTI_THREADING;
		boolean metrics = GlobalVariables.ENABLE_METRICS_DISPLAY;
		boolean aggregate = GlobalVariables.ENABLE_AGGREGATE_WRITE;
		boolean json = GlobalVariables.ENABLE_JSON_WRITE;
		boolean binary = GlobalVariables.ENABLE_TRAJECTORY_BINARY_WRITE;
		int speeds = GlobalVariables.SIMULATION_SPEED_REFRESH_INTERVAL;
		int network = GlobalVariables.SIMULATION_NETWORK_REFRESH_INTERVAL;
		int zones = GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL;
		int signals = GlobalVariables.SIMULATION_SIGNAL_REFRESH_INTERVAL;
		int charging = GlobalVariables.SIMULATION_CHARGING_STATION_REFRESH_INTERVAL;
		var worker = new ThreadedScheduler(1) {
			@Override public void paraZoneStep() { phases.add("zones"); }
			@Override public void paraSignalStep() { phases.add("signals"); }
			@Override public void paraChargingStationStep() { phases.add("charging"); }
			@Override public void paraRoadStep() { phases.add("roads"); }
		};
		try {
			GlobalVariables.MULTI_THREADING = true;
			GlobalVariables.SYNCHRONIZED = false;
			GlobalVariables.SIMULATION_STOP_TIME = 18000;
			GlobalVariables.SIMULATION_SPEED_REFRESH_INTERVAL = 18000;
			GlobalVariables.SIMULATION_NETWORK_REFRESH_INTERVAL = 1500;
			GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL = 300;
			GlobalVariables.SIMULATION_SIGNAL_REFRESH_INTERVAL = 5;
			GlobalVariables.SIMULATION_CHARGING_STATION_REFRESH_INTERVAL = 150;
			GlobalVariables.ENABLE_METRICS_DISPLAY = GlobalVariables.ENABLE_AGGREGATE_WRITE = false;
			GlobalVariables.ENABLE_JSON_WRITE = GlobalVariables.ENABLE_TRAJECTORY_BINARY_WRITE = false;
			cityContext = new CityContext() {
				@Override public void updateBackgroundSpeeds() { phases.add("speeds"); }
				@Override public void modifyRoadNetwork() { phases.add("network"); }
			};
			tscheduler = worker;
			dataCollector = new DataCollector();
			dataContext = new DataCollectionContext() {
				@Override public void startTick() { phases.add("open"); }
				@Override public void stopTick() { phases.add("close"); }
			};
			TickSchedule schedule = new TickSchedule();
			schedule.execute(0);
			assertEquals(List.of("open", "speeds", "network", "zones", "signals", "charging", "close"), phases);
			phases.clear();
			schedule.execute(1);
			assertEquals(List.of("open", "roads", "close"), phases);
			phases.clear();
			int refresh = GlobalVariables.SIMULATION_NETWORK_REFRESH_INTERVAL;
			rebaseClock(refresh - 1, false);
			assertTrue(advanceClock());
			new TickSchedule().execute(getCurrentTick());
			assertEquals(List.of("open", "network", "zones", "signals", "charging", "roads", "close"), phases);
		} finally {
			worker.shutdownScheduler();
			LaneAccessControl.reset();
			cityContext = originalCity;
			tscheduler = originalScheduler;
			dataCollector = originalCollector;
			dataContext = originalData;
			GlobalVariables.MULTI_THREADING = parallel;
			GlobalVariables.ENABLE_METRICS_DISPLAY = metrics;
			GlobalVariables.ENABLE_AGGREGATE_WRITE = aggregate;
			GlobalVariables.ENABLE_JSON_WRITE = json;
			GlobalVariables.ENABLE_TRAJECTORY_BINARY_WRITE = binary;
			GlobalVariables.SIMULATION_SPEED_REFRESH_INTERVAL = speeds;
			GlobalVariables.SIMULATION_NETWORK_REFRESH_INTERVAL = network;
			GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL = zones;
			GlobalVariables.SIMULATION_SIGNAL_REFRESH_INTERVAL = signals;
			GlobalVariables.SIMULATION_CHARGING_STATION_REFRESH_INTERVAL = charging;
		}
	}
}
