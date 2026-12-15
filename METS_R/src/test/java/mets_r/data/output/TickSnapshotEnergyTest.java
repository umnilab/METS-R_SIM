package mets_r.data.output;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import mets_r.mobility.Vehicle;

class TickSnapshotEnergyTest {
	private static EVSnapshot ev(int id, double energy) throws Throwable {
		return new EVSnapshot(id, 0, 0, 0, 0, 0, 2, 1, 2, 0, Vehicle.EV, 30, energy, 10, 1);
	}

	private static ETaxiSnapshot taxi(int id, int type, double energy) throws Throwable {
		return new ETaxiSnapshot(id, 0, 0, 0, 0, 0, 4, 1, 2, 0, type, 30, energy, 10, 0);
	}

	private static void finish(TickSnapshot tick) {
		tick.logFrameSummary(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 99, null);
	}

	@Test
	void orderedReductionRoundsOnlyAfterAllVehiclesAreCounted() throws Throwable {
		var forward = new TickSnapshot(10);
		var reverse = new TickSnapshot(10);
		// Each 1 is below the float resolution of 2^24. Summing as floats
		// would lose both contributions when the largest vehicle arrives first.
		for (int id = 1; id <= 3; id++) {
			forward.logPrivateEV(ev(id, id == 1 ? 16_777_216 : 1));
			reverse.logPrivateEV(ev(4 - id, id == 3 ? 16_777_216 : 1));
		}
		finish(forward);
		finish(reverse);
		assertEquals(16_777_218f, forward.getPrivateEVEnergy());
		assertEquals(forward.getPrivateEVEnergy(), reverse.getPrivateEVEnergy());
		assertEquals(2f, forward.getMeanSpeed());
	}

	@Test
	void energyFollowsFinalGroupRecordsIncludingChargingAndAttack() throws Throwable {
		var tick = new TickSnapshot(20);
		tick.logPrivateEV(ev(1, 100));
		assertFalse(tick.hasFrameSummary());
		assertEquals(100f, tick.getEnergyConsumption());
		tick.logPrivateEV(ev(1, 1));
		tick.logETaxi(taxi(2, Vehicle.EV, 2), Vehicle.CHARGING_TRIP, false);
		tick.logETaxi(taxi(3, Vehicle.ETAXI, 3), Vehicle.OCCUPIED_TRIP, false);
		tick.logETaxi(taxi(4, Vehicle.ETAXI, 4), Vehicle.PICKUP_TRIP, false);
		tick.logETaxi(taxi(5, Vehicle.ETAXI, 5), Vehicle.CHARGING_TRIP, false);
		tick.logETaxi(taxi(6, Vehicle.ETAXI, 99), Vehicle.OCCUPIED_TRIP, false);
		tick.logETaxi(taxi(6, Vehicle.ETAXI, 6), Vehicle.OCCUPIED_TRIP, true);
		tick.logBus(new BusSnapshot(7, 1, 0, 0, 0, 0, 0, 6, 0, 50, 7, 10, 0));
		tick.logRoadSummary(9, 0);
		finish(tick);
		assertTrue(tick.hasFrameSummary());
		assertEquals(3f, tick.getPrivateEVEnergy());
		assertEquals(18f, tick.getETaxiEnergy());
		assertEquals(7f, tick.getEBusEnergy());
		assertEquals(28f, tick.getEnergyConsumption());
		assertEquals(4f, tick.getMeanSpeed());
		assertEquals(9, tick.getVehicleCount());
	}

	@Test
	void explicitEnergiesOverrideAllGroupsAndEmptyFramesUseFallbackSpeed() throws Throwable {
		var tick = new TickSnapshot(30);
		tick.logPrivateEV(ev(1, 100));
		tick.logFrameSummary(0, 0, 0, 0, 0, 0, 0, 0, 0, 7, 8, 3, 99, null);
		assertEquals(0f, tick.getPrivateEVEnergy());
		assertEquals(7f, tick.getETaxiEnergy());
		assertEquals(8f, tick.getEBusEnergy());
		assertEquals(15f, tick.getEnergyConsumption());
		assertEquals(2f, tick.getMeanSpeed());
		assertEquals(3, tick.getVehicleCount());
		var empty = new TickSnapshot(40);
		finish(empty);
		assertEquals(99f, empty.getMeanSpeed());
		assertEquals(0f, empty.getEnergyConsumption());
	}
}
