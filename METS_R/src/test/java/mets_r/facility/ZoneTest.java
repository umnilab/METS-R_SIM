package mets_r.facility;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import mets_r.GlobalVariables;
import mets_r.SnapshotUtil;
import mets_r.mobility.Request;

@Isolated
class ZoneTest {
	private final Random random = GlobalVariables.RandomGenerator;
	private final int interval = GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL;
	private Zone zone;

	@BeforeEach
	void setUp() {
		GlobalVariables.RandomGenerator = new Random(42);
		GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL = 10;
		zone = new Zone(1, -1, 0);
	}

	@AfterEach
	void restoreSettings() {
		GlobalVariables.RandomGenerator = random;
		GlobalVariables.SIMULATION_ZONE_REFRESH_INTERVAL = interval;
	}

	private void refreshQueues() {
		zone.passengerWaitTaxi();
		zone.passengerWaitBus();
	}

	@Test
	void startsWaitingAfterInboxDrainAndFreezesAllQueuesOnReset() {
		Request taxi = request(60), bus = request(60), shared = request(60);
		zone.insertTaxiPass(taxi);
		zone.insertBusPass(bus);
		zone.addSharableTaxiPass(shared, 2);
		refreshQueues();
		assertEquals(0, taxi.getCurrentWaitingTime());
		assertEquals(0, bus.getCurrentWaitingTime());
		zone.processToAddPassengers();
		refreshQueues();
		assertEquals(10, SnapshotUtil.snapshotRequest(taxi).get("currentWaitingTime"));
		assertEquals(10, SnapshotUtil.snapshotRequest(bus).get("currentWaitingTime"));
		assertEquals(20, SnapshotUtil.snapshotRequest(shared).get("currentWaitingTime"));

		zone.clearRuntimeState();
		assertTrue(zone.getSharableRequestForTaxi().isEmpty());
		zone.addTaxiPass(taxi);
		zone.addBusPass(bus);
		zone.addSharableTaxiPass(shared, 2);
		refreshQueues();
		assertEquals(20, taxi.getCurrentWaitingTime());
		assertEquals(20, bus.getCurrentWaitingTime());
		assertEquals(30, shared.getCurrentWaitingTime());
	}

	@Test
	void expiresRequestsBehindPatientPassengersWithoutReorderingSurvivors() {
		for (int limit : List.of(90, 35, 40, 100)) {
			zone.addTaxiPass(request(limit));
			zone.addSharableTaxiPass(request(limit), 2);
			zone.addBusPass(request(limit));
		}
		for (int tick = 10; tick <= 40; tick += 10) {
			refreshQueues();
			assertEquals(tick < 40 ? 8 : 4, zone.getTaxiRequestNum());
			assertEquals(tick < 40 ? 4 : 2, zone.getBusRequestNum());
		}
		for (var queue : List.of(zone.getTaxiRequestQueue(), zone.getSharableRequestForTaxi().get(2),
				zone.getBusRequestQueue())) {
			assertEquals(List.of(90, 100), queue.stream().map(Request::getMaxWaitingTime).toList());
			assertTrue(queue.stream().allMatch(r -> r.getCurrentWaitingTime() == 40));
		}
		assertEquals(4, zone.numberOfLeavedTaxiRequest);
		assertEquals(8, zone.numberOfLeavedTaxiPassengers);
		assertEquals(160, zone.taxiLeavedPassWaitingTime);
		assertEquals(2, zone.numberOfLeavedBusRequest);
		assertEquals(4, zone.numberOfLeavedBusPassengers);
		assertEquals(80, zone.busLeavedPassWaitingTime);
	}

	private static Request request(int limit) {
		Request request = new Request(1, 2, 10, 20, 2);
		request.setMaxWaitingTime(limit);
		return request;
	}
}
