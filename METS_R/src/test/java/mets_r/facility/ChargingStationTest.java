package mets_r.facility;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Properties;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import mets_r.GlobalVariables;
import mets_r.behavior.charging.TaperedCharging;

@Isolated
class ChargingStationTest {
	private final Properties config = GlobalVariables.config;
	private final double taper = GlobalVariables.CHARGING_TAPER_START_SOC;
	private final double target = GlobalVariables.CHARGING_TARGET_SOC;

	private static double chargedSoc(double soc, double capacityKWh, double powerKW, double hours) {
		return new TaperedCharging().chargedSoc(soc, capacityKWh, powerKW, hours);
	}

	@AfterEach
	void restoreConfig() {
		GlobalVariables.config = config;
		GlobalVariables.CHARGING_TAPER_START_SOC = taper;
		GlobalVariables.CHARGING_TARGET_SOC = target;
	}

	private static void configure(String taper, String target) {
		Properties properties = new Properties();
		if (taper != null) properties.setProperty("CHARGING_TAPER_START_SOC", taper);
		if (target != null) properties.setProperty("CHARGING_TARGET_SOC", target);
		GlobalVariables.config = properties;
		GlobalVariables.reloadChargingConfig();
	}

	@Test
	void legacyPropertiesRetainTheOriginalCurveAndTarget() {
		configure(null, null);
		assertEquals(0.8, GlobalVariables.CHARGING_TAPER_START_SOC);
		assertEquals(0.9, GlobalVariables.CHARGING_TARGET_SOC);
		assertEquals(1.0 - 0.2 * Math.exp(-0.5),
				chargedSoc(0.7, 50, 50, 0.2), 1e-12);
		var step = ChargingStation.chargingStep(40, 50, 100, 1.0);
		assertTrue(step.finished());
		assertEquals(5.0, step.energyKWh());
	}

	@Test
	void customTaperCanStartMidIntervalAndTargetCapsEnergy() {
		configure("0.7", "0.85");
		double expectedSoc = 1.0 - 0.3 * Math.exp(-0.1 / 0.3);
		var step = ChargingStation.chargingStep(30, 50, 50, 0.2);
		assertFalse(step.finished());
		assertEquals(expectedSoc * 50 - 30, step.energyKWh(), 1e-12);
		assertEquals(expectedSoc, chargedSoc(0.7, 50, 50, 0.1), 1e-12);

		for (double energy : new double[] {40.0, 42.5, 45.0}) {
			var last = ChargingStation.chargingStep(energy, 50, 100, 1.0);
			assertTrue(last.finished());
			assertEquals(Math.max(0, 42.5 - energy), last.energyKWh());
		}
	}

	@Test
	void targetMayPrecedeTaperAndTaperCanBeDisabled() {
		configure(null, "0.7");
		assertEquals(5.0, ChargingStation.chargingStep(30, 50, 50, 1.0).energyKWh());
		configure("1", "1");
		assertEquals(0.95, chargedSoc(0.85, 50, 50, 0.1), 1e-12);
		assertTrue(ChargingStation.chargingStep(45, 50, 50, 0.2).finished());
		configure("0", null);
		assertEquals(1.0 - Math.exp(-0.1), chargedSoc(0, 50, 50, 0.1), 1e-12);
	}

	@Test
	void fullChargeFinishesWithoutExceedingRatedPower() {
		configure("0.8", "1");
		double energy = 40;
		for (int i = 0; i < 500; i++) {
			var step = ChargingStation.chargingStep(energy, 50, 100, 1.0 / 120);
			assertTrue(step.energyKWh() >= 0 && step.energyKWh() <= 100.0 / 120 + 1e-12);
			energy += step.energyKWh();
			if (step.finished()) {
				assertEquals(50, energy, 1e-12);
				return;
			}
		}
		fail("A full-charge request must release the charger");
	}

	@Test
	void invalidFractionsLeavePreviousSettingsIntact() {
		configure("0.65", "0.95");
		for (String invalid : new String[] {"NaN", "Infinity", "-0.1", "1.1", "text"}) {
			assertThrows(IllegalArgumentException.class, () -> configure(invalid, "0.9"));
			assertThrows(IllegalArgumentException.class, () -> configure("0.8", invalid));
		}
		assertThrows(IllegalArgumentException.class, () -> configure("0.8", "0"));
		assertEquals(0.65, GlobalVariables.CHARGING_TAPER_START_SOC);
		assertEquals(0.95, GlobalVariables.CHARGING_TARGET_SOC);
	}
}
