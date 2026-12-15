package mets_r;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import mets_r.facility.Signal;
import mets_r.facility.SignalContext;

/** Exercise the calendar against the original full-scan state machine. */
@Isolated
@Timeout(10)
class SignalCalendarTest {
	private final int initialTick = ContextCreator.getCurrentTick();
	private final float stepSize = GlobalVariables.SIMULATION_STEP_SIZE;
	private final SignalContext signals = new SignalContext();

	@BeforeEach
	void initializeClock() {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
		tick(0);
	}

	@AfterEach
	void restoreClock() {
		GlobalVariables.SIMULATION_STEP_SIZE = stepSize;
		tick(initialTick);
	}

	private static void tick(int tick) {
		ContextCreator.rebaseClock(tick, false);
	}

	private static class CountingSignal extends Signal {
		int calls;
		CountingSignal(int id) {
			super(id, "test", List.of(30, 3, 20), 0);
		}
		@Override public synchronized void step() {
			calls++;
			super.step();
		}
	}

	@Test
	void skipsDormantSignalsAndCatchesUpZeroAndOffGridPhases() {
		var dormant = new CountingSignal(1);
		var scheduled = new CountingSignal(2);
		var reference = new CountingSignal(3);
		signals.put(1, dormant);
		signals.put(2, scheduled);
		for (Signal signal : List.of(scheduled, reference)) {
			signal.restoreState(Signal.Green, 3, new ArrayList<>(List.of(4, 0, 7)));
		}
		for (int tick = 0; tick <= 100; tick += 5) {
			tick(tick);
			signals.stepDueSignals();
			reference.step();
			assertEquals(reference.getState(), scheduled.getState());
			assertEquals(reference.getNextUpdateTick(), scheduled.getNextUpdateTick());
		}
		assertEquals(0, dormant.calls);
		assertTrue(scheduled.calls > 0 && scheduled.calls < reference.calls);
	}

	@Test
	void externalTimingChangesAndRewindsReplaceOldDeadlines() {
		var signal = new CountingSignal(10);
		signals.put(10, signal);
		signals.stepDueSignals();
		assertTrue(signal.setPhase(Signal.Green, 29));
		tick(5);
		signals.stepDueSignals();
		assertEquals(Signal.Yellow, signal.getState());
		assertEquals(20, signal.getNextUpdateTick());
		assertTrue(signal.updatePhaseTiming(List.of(3, 1, 2)));
		tick(10);
		signals.stepDueSignals();
		assertEquals(Signal.Red, signal.getState());
		assertTrue(signal.setPhasePlan(List.of(20, 1, 3), Signal.Green, 0));
		tick(20);
		signals.stepDueSignals();
		assertEquals(2, signal.calls, "postponed deadline must discard the stale entry");
		assertTrue(signal.setPhasePlanInTicks(List.of(2, 1, 7), Signal.Green, 1));
		tick(25);
		signals.stepDueSignals();
		assertEquals(Signal.Red, signal.getState());
		assertEquals(29, signal.getNextUpdateTick());
		tick(0);
		signal.restoreState(Signal.Green, 4, new ArrayList<>(List.of(7, 2, 3)));
		signals.stepDueSignals();
		tick(5);
		signals.stepDueSignals();
		assertEquals(Signal.Yellow, signal.getState());
		assertEquals(6, signal.getNextUpdateTick());
	}

	@Test
	void changingMembershipDoesNotKeepOldSignalsAliveInTheSchedule() {
		var removed = new CountingSignal(1);
		var replacement = new CountingSignal(1);
		signals.put(1, removed);
		signals.stepDueSignals();
		signals.remove(1);
		signals.put(1, replacement);
		tick(150);
		signals.stepDueSignals();
		assertEquals(0, removed.calls);
		assertEquals(1, replacement.calls);
	}

	@Test
	void controllerEditDuringScanIsVisibleAtNextRefresh() throws Exception {
		var entered = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		var editing = new CountingSignal(1);
		var blocking = new CountingSignal(2) {
			@Override public synchronized void step() {
				entered.countDown();
				try {
					assertTrue(release.await(3, TimeUnit.SECONDS));
				} catch (InterruptedException interrupted) {
					throw new AssertionError(interrupted);
				}
				super.step();
			}
		};
		assertTrue(blocking.setPhasePlanInTicks(List.of(5, 3, 8), Signal.Green, 0));
		signals.put(1, editing);
		signals.put(2, blocking);
		tick(5);
		var scan = new FutureTask<Void>(() -> { signals.stepDueSignals(); return null; });
		Thread.ofPlatform().daemon().start(scan);
		try {
			assertTrue(entered.await(3, TimeUnit.SECONDS));
			assertTrue(editing.setPhasePlanInTicks(List.of(4, 6, 6), Signal.Green, 0));
		} finally {
			release.countDown();
		}
		scan.get(3, TimeUnit.SECONDS);
		tick(10);
		signals.stepDueSignals();
		assertEquals(Signal.Yellow, editing.getState());
		assertEquals(15, editing.getNextUpdateTick());
	}
}
