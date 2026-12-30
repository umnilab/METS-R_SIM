package mets_r;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class GlobalVariablesTest {
	@Test
	void spreadMustBeAFiniteNumberOfAtLeastZero() {
		assertEquals(0, GlobalVariables.requireNonNegative("DESIRED_SPEED_STD", 0));
		assertEquals(0.5, GlobalVariables.requireNonNegative("DESIRED_SPEED_STD", 0.5));
		for (double bad : new double[] { -0.1, Double.NaN, Double.POSITIVE_INFINITY }) {
			var error = assertThrows(IllegalArgumentException.class,
					() -> GlobalVariables.requireNonNegative("DESIRED_SPEED_STD", bad));
			assertTrue(error.getMessage().startsWith("DESIRED_SPEED_STD"));
		}
	}
}
