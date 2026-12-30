package mets_r.behavior.lanechanging;

import static org.junit.jupiter.api.Assertions.*;

import mets_r.GlobalVariables;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MergeApproachTest {
	private final float step = GlobalVariables.SIMULATION_STEP_SIZE;

	@BeforeEach
	void shortSteps() {
		GlobalVariables.SIMULATION_STEP_SIZE = 0.2f;
	}

	@AfterEach
	void restoreStep() {
		GlobalVariables.SIMULATION_STEP_SIZE = step;
	}

	@ParameterizedTest
	@CsvSource({
		"30, 3.5", "30, 7", // high-speed approaches
		"8, 3.5", "8, 7", // 8 m/s is above the braking threshold for one change and below it for two
		"0, 3.5", "15, 0" // start from rest or brake directly to a stop
	})
	void profileBrakesSmoothlyAndLeavesTimeForTheManeuver(double speed, double seconds) {
		double dt = GlobalVariables.SIMULATION_STEP_SIZE, creep = 2.6 / seconds;
		double room = 400, v = speed, time = 0, reached = Double.NaN;
		while (room > 0.02 && time < 300) {
			// A driver who would like to go back to the initial speed.
			double wanted = Math.min(2, (Math.max(speed, 3) - v) / dt);
			double acceleration = Math.min(wanted, MergeApproach.acceleration(v, room, seconds, creep));
			assertTrue(acceleration >= -MergeApproach.BRAKING - 1e-6, "braked with " + acceleration + " at " + room);
			double next = Math.max(0, v + acceleration * dt);
			room -= 0.5 * (v + next) * dt;
			v = next;
			time += dt;
			assertTrue(v <= creep + 1e-6 || room >= v * seconds - 1e-6, "too fast for the maneuver at " + room);
			if (Double.isNaN(reached) && room < 100) reached = time;
		}
		assertTrue(room <= 0.02 && room > -0.01, "stops at the last merging point, not at " + room);
		assertTrue(v < 0.3);
		assertTrue(time - reached < 60, "reaches it in reasonable time, not " + (time - reached));
	}

	@ParameterizedTest
	@CsvSource({"14, 7", "10.5, 3.5", "0, 3.5"})
	void speedThatFitsIsKeptThroughTheManeuver(double room, double seconds) {
		double dt = GlobalVariables.SIMULATION_STEP_SIZE, creep = 2.6 / seconds, v = Math.max(creep, room / seconds);
		for (double left = seconds; left > dt + 1e-6; left -= dt) {
			assertEquals(0, MergeApproach.accelerationWhileChanging(v, room, room + 2.6, left, dt, creep), 1e-6);
			room -= v * dt;
		}
		assertEquals(Double.POSITIVE_INFINITY,
				MergeApproach.accelerationWhileChanging(v, room, room + 2.6, dt, dt, creep));
	}
}
