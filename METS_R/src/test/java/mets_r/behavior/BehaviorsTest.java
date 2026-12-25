package mets_r.behavior;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BehaviorsTest {
	@ParameterizedTest
	@ValueSource(strings = {"HERMAN", "KRAUSS", "IDM", "WIEDEMANN74", "WIEDEMANN99"})
	void carFollowingModelsCarryTheNameThatSelectsThem(String name) {
		assertEquals(name, Behaviors.carFollowing(name).name());
	}

	@ParameterizedTest
	@ValueSource(strings = {"AHMED", "LC2013"})
	void laneChangingModelsCarryTheNameThatSelectsThem(String name) {
		assertEquals(name, Behaviors.laneChanging(name).name());
	}

	@Test
	void unknownNamesAreRejectedWithTheValidOnes() {
		var following = assertThrows(IllegalArgumentException.class, () -> Behaviors.carFollowing("KRAUS"));
		assertEquals("Unknown CAR_FOLLOWING_MODEL 'KRAUS'. Use HERMAN, KRAUSS, IDM, WIEDEMANN74 or WIEDEMANN99.",
				following.getMessage());
		var changing = assertThrows(IllegalArgumentException.class, () -> Behaviors.laneChanging(""));
		assertEquals("Unknown LANE_CHANGING_MODEL ''. Use AHMED or LC2013.", changing.getMessage());
	}
}
