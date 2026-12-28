package mets_r.mobility;

import java.io.IOException;
import java.util.function.BooleanSupplier;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;
import mets_r.behavior.Behaviors;
import mets_r.behavior.ChargingVehicleBehavior;
import mets_r.facility.ChargingStation;
import mets_r.facility.Road;

/** Tracks battery energy and charging stops shared by private EVs, taxis and buses. */
public class ElectricVehicle extends Vehicle {
	// --- Private fields ---

	private EnergyParameters energyParameters;

	/** Charger type chosen for this stop, or NONE_OF_THE_ABOVE to take what the station assigns. */
	private int chargerType_ = ChargingStation.NONE_OF_THE_ABOVE;

	/** State before this charging stop, to resume an interrupted trip afterwards. */
	private int stateBeforeCharging_ = Vehicle.NONE_OF_THE_ABOVE;

	// --- Protected fields ---

	protected double batteryCapacity; // the battery capacity
	protected double batteryLevel; // current battery level, unit KWh
	protected double mass; // mass of the vehicle in kg
	protected boolean onChargingRoute_ = false;
	protected double totalConsume; // Total energy consumption by this vehicle
	protected double tripConsume; // Energy consumption for the latest accomplished trip
	protected double linkConsume; // Parameters for storing energy consumptions
	protected double lowerBatteryRechargeLevel_; // unit: kwh
	protected double higherBatteryRechargeLevel_; // unit: kwh
	protected double metersPerKwh; // For charging planning, unit: m/kwh

	// --- Public fields ---

	// Session duration, queue wait and battery level on arrival.
	public int chargingTime = 0;
	public int chargingWaitingTime = 0;
	public double initialChargingState = 0;

	// --- Construction and initial charge ---

	public ElectricVehicle(int vType, int vSensor) {
		this(vType, vSensor, GlobalVariables.DEFAULT_VEHICLE_LENGTH);
	}

	public ElectricVehicle(int vType, int vSensor, double length) {
		super(vType, vSensor, length);
		initializeEVFields(GlobalVariables.EV_BATTERY, GlobalVariables.EV_MASS,
				GlobalVariables.EV_METERS_PER_KWH, GlobalVariables.RECHARGE_LEVEL_LOW,
				GlobalVariables.RECHARGE_LEVEL_HIGH);
	}

	public ElectricVehicle(double maximumAcceleration, double maximumDeceleration,
			int vClass, int vSensor, double length) {
		super(maximumAcceleration, maximumDeceleration, vClass, vSensor, length);
		initializeEVFields(GlobalVariables.EV_BATTERY, GlobalVariables.EV_MASS,
				GlobalVariables.EV_METERS_PER_KWH, GlobalVariables.RECHARGE_LEVEL_LOW,
				GlobalVariables.RECHARGE_LEVEL_HIGH);
	}

	protected void initializeEVFields(double battery_capacity, double mass, double meters_per_kwh, double recharge_low, double reacharge_high) {
		this.batteryCapacity = battery_capacity;
		this.batteryLevel = reacharge_high * this.batteryCapacity
				+ this.rand.nextDouble() * (1 - reacharge_high) * this.batteryCapacity; 
		this.mass = mass; // vehicle's mass
		this.lowerBatteryRechargeLevel_ = recharge_low * this.batteryCapacity;
		this.higherBatteryRechargeLevel_ = reacharge_high * this.batteryCapacity;
		this.metersPerKwh = meters_per_kwh;
	}

	/** Apply creation overrides without drawing a new random SOC or changing recharge ratios. */
	public void configureInitialBattery(Double capacity, Double soc) {
		if (capacity == null && soc == null) return;
		if (capacity != null && (!Double.isFinite(capacity) || capacity <= 0.0)) {
			throw new IllegalArgumentException("batteryCapacity must be finite and positive");
		}
		if (soc != null && (!Double.isFinite(soc) || soc < 0.0 || soc > 1.0)) {
			throw new IllegalArgumentException("initialSoc must be in [0, 1]");
		}
		double initialSoc = soc == null ? this.getSoC() : soc;
		if (capacity != null) {
			double lowerRatio = this.lowerBatteryRechargeLevel_ / this.batteryCapacity;
			double higherRatio = this.higherBatteryRechargeLevel_ / this.batteryCapacity;
			this.batteryCapacity = capacity;
			this.lowerBatteryRechargeLevel_ = lowerRatio * capacity;
			this.higherBatteryRechargeLevel_ = higherRatio * capacity;
		}
		this.batteryLevel = clampBatteryLevel(initialSoc * this.batteryCapacity);
	}

	// --- Trip completion, road entry and reporting ---

	@Override
	public void reachDest() {
		if (this.onChargingRoute_) {
			String formated_msg = ContextCreator.getCurrentTick() + "," + this.getID() + ",4,"
					+ this.getOriginID() + "," + this.getDestID() + "," + this.getOriginRoad() + ","
					+ this.getDestRoad() + "," + this.getAccummulatedDistance() + ","
					+ this.getDepTime() + "," + this.getTripConsume() + ",-1,0,0,0,0,0,0,0\r\n";
			if (ContextCreator.agg_logger != null) {
				try {
					ContextCreator.agg_logger.ev_logger.write(formated_msg);
				} catch (IOException e) {
					e.printStackTrace();
				}
			}
			super.reachDestButNotLeave(); 
			super.leaveNetwork(); // remove from the network
			// Add to the charging station
			ContextCreator.logger.debug("Vehicle arriving at charging station:" + this.getID());
			ChargingStation cs = ContextCreator.getChargingStationContext().get(this.getDestID());
			cs.receiveEV(this);
			this.tripConsume = 0;
		}
		else {
			// Log the trip consume here
			String formated_msg = ContextCreator.getCurrentTick() + "," + this.getID() + "," + this.getState()
			        + "," + this.getOriginID() + "," + this.getDestID() + "," + this.getOriginRoad() + "," + this.getDestRoad() + "," + this.getAccummulatedDistance() + ","
					+ this.getDepTime() + "," + this.getTripConsume() + ",-1,"
					+ "0,0,0,0,0,0,0\r\n";
			if (ContextCreator.agg_logger != null) {
				try {
					ContextCreator.agg_logger.ev_logger.write(formated_msg);
				} catch (IOException e) {
					e.printStackTrace();
				}
			}
			this.tripConsume = 0;
			this.reachDestButNotLeave();
			
			if(this.getState() == Vehicle.PRIVATE_TRIP) {
				ContextCreator.getZoneContext().get(this.getDestID()).arrivedPrivateEVTrip += 1;
			}
			if(this.activityPlan.size() >= 2) { 
		    	this.vehicleState = Vehicle.PRIVATE_TRIP;
		    	this.setNextPlan();
		    	this.departure();
		    }
			else {
				this.vehicleState = Vehicle.NONE_OF_THE_ABOVE; // The trip is over, even if the EV goes to charge now.
				if (!this.goChargingIfNeeded(() -> true)) this.leaveNetwork();
			}
		}
	}

	@Override
	public void appendToRoad(Road road) {
		super.appendToRoad(road);
		
		if (this.getState() == Vehicle.PRIVATE_TRIP && this.charging().needsChargingEnRoute(this) && this.goCharging()) {
			ContextCreator.logger.warn("Vehicle " + this.getID() + " has too little battery to finish its trip: "
					+ this.batteryLevel + " kWh. It charges first.");
		}
	}

	@Override
	public void reportStatus() {
		if(this.getVehicleSensorType() == Vehicle.CV2X || this.getVehicleSensorType() == Vehicle.DSRC ) {
			// Send V2X data for CAV applications
			if(ContextCreator.kafkaManager != null) {
				ContextCreator.kafkaManager.produceBSM(this, this.getCurrentCoord(), this.getVehicleSensorType());
			}
		}
		super.reportStatus();
	}

	// --- Planning and completing a charging stop ---

	/** The charging rules for this kind of vehicle. */
	public ChargingVehicleBehavior charging() {
		return Behaviors.privateCharging;
	}

	protected boolean goChargingIfNeeded(BooleanSupplier canBeSpared) {
		return this.charging().needsCharging(this, canBeSpared) && this.goCharging();
	}

	/**
	 * Let the built-in rules send this vehicle to a charger.
	 *
	 * @return false, without any change, if the control API owns charging or no charger is usable
	 */
	public boolean goCharging() {
		if (GlobalVariables.CHARGING_CONTROLLED_BY_CONTROL_APIS) return false;
		if (this.getDestID() < 0) { // Station IDs are negative.
			ContextCreator.logger.warn("Vehicle " + this.getID() + " is already on route to charging.");
			return false;
		}
		int chargerType = this.charging().chargerType(this);
		ChargingStation station = this.charging().selectStation(this, chargerType);
		if (station == null) {
			ContextCreator.logger.warn("Vehicle " + this.getID() + " cannot find charging station at coordinate: " + this.getCurrentCoord());
			return false;
		}
		this.planCharging(station, chargerType, this.getDestID(), this.getDestRoad());
		this.departure();
		ContextCreator.logger.debug("Vehicle " + this.getID() + " is on route to charging.");
		return true;
	}

	/** Head for the station first, then for the given destination, then for any trips queued behind it. */
	public void planCharging(ChargingStation station, int chargerType, int nextZone, int nextRoad) {
		this.chargerType_ = chargerType;
		this.stateBeforeCharging_ = this.getState();
		this.onChargingRoute_ = true;
		this.setState(Vehicle.CHARGING_TRIP);
		this.activityPlan.add(1, new Plan(station.getID(), station.getClosestRoad(true), ContextCreator.getNextTick()));
		this.activityPlan.add(2, new Plan(nextZone, nextRoad, ContextCreator.getNextTick()));
		this.setNextPlan();
	}

	// Charge the battery.
	public void chargeItself(double batteryValue) {
		chargingTime += GlobalVariables.SIMULATION_CHARGING_STATION_REFRESH_INTERVAL;
		batteryLevel = clampBatteryLevel(batteryLevel + Math.max(0.0, batteryValue));
	}

	public void finishCharging(Integer chargerID, String chargerType) {
		this.logCharging(chargerID, chargerType);

		//Put vehicle back to the departure link of the charging station
		this.onChargingRoute_ = false;
		this.setNextPlan(); // Return to where it was before goCharging
		// Without a trip to finish, the way back still belongs to the charging trip.
		this.setState(this.stateBeforeCharging_ == Vehicle.PRIVATE_TRIP ? Vehicle.PRIVATE_TRIP : Vehicle.CHARGING_TRIP);
		this.departure(ContextCreator.getChargingStationContext().get(chargerID).getClosestRoad(false));
	}

	// Write the finished session and reset its timers.
	protected void logCharging(Integer chargerID, String chargerType) {
		String formated_msg = ContextCreator.getCurrentTick() + "," + chargerID + "," + this.getID() + ","
				+ this.getVehicleClass() + "," + chargerType + "," + this.chargingWaitingTime + ","
				+ this.chargingTime + "," + this.initialChargingState + "\r\n";
		if (ContextCreator.agg_logger != null) {
			try {
				ContextCreator.agg_logger.charger_logger.write(formated_msg);
			} catch (IOException e) {
				e.printStackTrace();
			}
		}
		this.chargingWaitingTime = 0;
		this.chargingTime = 0;
	}

	// --- Energy accounting for one tick ---

	@Override
	public void updateBatteryLevel() {
		double tickEnergy = calculateEnergy(); // The energy consumption(kWh) for this tick
		applyTickEnergy(tickEnergy);
	}

	// EV energy consumption model
	// Fiori, C., Ahn, K., & Rakha, H. A. (2016). Power-based electric vehicle
	// energy consumption model: Model development and validation. Applied Energy,
	// 168, 257 268.
	// P = (ma + mgcos(\theta)\frac{C_r}{1000)(c_1v+c_2) + 1/2 \rho_0
	// AC_Dv^2+mgsin(\theta))v
	public double calculateEnergy() {
		double velocity = currentSpeed(); // obtain the speed
		double acceleration = currentAcc(); // obtain the acceleration
		if (!this.movingFlag) { // static vehicles still consume auxiliary power
			velocity = 0;
			acceleration = 0;
		}
		double slope = 0.0f; // positive: uphill; negative: downhill, this is always 0, change this if the
								// slope data is available
		double dt = GlobalVariables.SIMULATION_STEP_SIZE; // the length of one tick
		double gravity = this.energyGravity();
		double airDensity = this.energyAirDensity();
		double frontalArea = this.energyFrontalArea();
		double dragCoefficient = this.energyDragCoefficient();
		double rollingCoefficient = this.energyRollingCoefficient();
		double rollingC1 = this.energyRollingC1();
		double rollingC2 = this.energyRollingC2();
		double motorEfficiency = this.energyMotorEfficiency();
		double gearEfficiency = this.energyGearEfficiency();
		double auxiliaryPower = this.energyAuxiliaryPower();
		double f1 = getMass() * acceleration;
		double f2 = getMass() * gravity * Math.cos(slope) * rollingCoefficient / 1000
				* (rollingC1 * velocity + rollingC2);
		double f3 = 0.5 * airDensity * frontalArea * dragCoefficient * velocity * velocity;
		double f4 = getMass() * gravity * Math.sin(slope);
		double F = f1 + f2 + f3 + f4;
		double Pte = F * velocity;
		double Pbat;
		if (Pte >= 0) {
			Pbat = (Pte / motorEfficiency + auxiliaryPower) / gearEfficiency;
		} else {
			double nrb = 0.0;
			if (Math.abs(acceleration) > 1e-6) {
				nrb = 1 / Math.exp(this.energyRegenCoefficient() / Math.abs(acceleration)); // From Fiori eq. (10)
			}
			Pbat = Pte * nrb + auxiliaryPower / gearEfficiency;
		}
		double energyConsumption = Pbat * dt / (3600 * 1000); // W*s to kWh
		return energyConsumption;
	}

	protected void applyTickEnergy(double tickEnergy) {
		totalConsume += tickEnergy;
		linkConsume += tickEnergy;
		tripConsume += tickEnergy;
		batteryLevel = clampBatteryLevel(batteryLevel - tickEnergy);
	}

	protected double clampBatteryLevel(double level) {
		return Math.max(0.0, Math.min(this.batteryCapacity, level));
	}

	// --- Energy model defaults and overrides ---

	/** Optional per-vehicle coefficients; null values retain the vehicle type's defaults. */
	public static class EnergyParameters {
		public Double frontalArea, dragCoefficient, rollingCoefficient, rollingC1, rollingC2;
		public Double motorEfficiency, gearEfficiency, auxiliaryPower, regenCoefficient;

		public EnergyParameters() {}

		private EnergyParameters(EnergyParameters source) {
			this.frontalArea = source.frontalArea;
			this.dragCoefficient = source.dragCoefficient;
			this.rollingCoefficient = source.rollingCoefficient;
			this.rollingC1 = source.rollingC1;
			this.rollingC2 = source.rollingC2;
			this.motorEfficiency = source.motorEfficiency;
			this.gearEfficiency = source.gearEfficiency;
			this.auxiliaryPower = source.auxiliaryPower;
			this.regenCoefficient = source.regenCoefficient;
		}

		public String validationError() {
			if (frontalArea != null && (!Double.isFinite(frontalArea) || frontalArea <= 0.0)) {
				return "energyParameters.frontalArea must be finite and positive";
			}
			String[] names = {"dragCoefficient", "rollingCoefficient", "rollingC1", "rollingC2",
					"auxiliaryPower", "regenCoefficient"};
			Double[] values = {dragCoefficient, rollingCoefficient, rollingC1, rollingC2,
					auxiliaryPower, regenCoefficient};
			for (int i = 0; i < values.length; i++) {
				if (values[i] != null && (!Double.isFinite(values[i]) || values[i] < 0.0)) {
					return "energyParameters." + names[i] + " must be finite and non-negative";
				}
			}
			if (motorEfficiency != null && (!Double.isFinite(motorEfficiency)
					|| motorEfficiency <= 0.0 || motorEfficiency > 1.0)) {
				return "energyParameters.motorEfficiency must be in (0, 1]";
			}
			if (gearEfficiency != null && (!Double.isFinite(gearEfficiency)
					|| gearEfficiency <= 0.0 || gearEfficiency > 1.0)) {
				return "energyParameters.gearEfficiency must be in (0, 1]";
			}
			return null;
		}
	}

	public void setEnergyParameters(EnergyParameters parameters) {
		EnergyParameters copy = parameters == null ? null : new EnergyParameters(parameters);
		String error = copy == null ? null : copy.validationError();
		if (error != null) throw new IllegalArgumentException(error);
		this.energyParameters = copy;
	}

	public EnergyParameters getEnergyParameters() {
		return this.energyParameters == null ? null : new EnergyParameters(this.energyParameters);
	}

	protected double energyGravity() { return GlobalVariables.EV_ENERGY_GRAVITY; }
	protected double energyAirDensity() { return GlobalVariables.EV_ENERGY_AIR_DENSITY; }
	protected double defaultEnergyFrontalArea() { return GlobalVariables.EV_ENERGY_FRONTAL_AREA; }
	protected double defaultEnergyDragCoefficient() { return GlobalVariables.EV_ENERGY_DRAG_COEFFICIENT; }
	protected double defaultEnergyAuxiliaryPower() { return GlobalVariables.EV_ENERGY_AUXILIARY_POWER; }

	protected double energyFrontalArea() {
		return energyParameters != null && energyParameters.frontalArea != null
				? energyParameters.frontalArea : defaultEnergyFrontalArea();
	}

	protected double energyDragCoefficient() {
		return energyParameters != null && energyParameters.dragCoefficient != null
				? energyParameters.dragCoefficient : defaultEnergyDragCoefficient();
	}

	protected double energyRollingCoefficient() {
		return energyParameters != null && energyParameters.rollingCoefficient != null
				? energyParameters.rollingCoefficient : GlobalVariables.EV_ENERGY_ROLLING_COEFFICIENT;
	}

	protected double energyRollingC1() {
		return energyParameters != null && energyParameters.rollingC1 != null
				? energyParameters.rollingC1 : GlobalVariables.EV_ENERGY_ROLLING_C1;
	}

	protected double energyRollingC2() {
		return energyParameters != null && energyParameters.rollingC2 != null
				? energyParameters.rollingC2 : GlobalVariables.EV_ENERGY_ROLLING_C2;
	}

	protected double energyMotorEfficiency() {
		return energyParameters != null && energyParameters.motorEfficiency != null
				? energyParameters.motorEfficiency : GlobalVariables.EV_ENERGY_MOTOR_EFFICIENCY;
	}

	protected double energyGearEfficiency() {
		return energyParameters != null && energyParameters.gearEfficiency != null
				? energyParameters.gearEfficiency : GlobalVariables.EV_ENERGY_GEAR_EFFICIENCY;
	}

	protected double energyAuxiliaryPower() {
		return energyParameters != null && energyParameters.auxiliaryPower != null
				? energyParameters.auxiliaryPower : defaultEnergyAuxiliaryPower();
	}

	protected double energyRegenCoefficient() {
		return energyParameters != null && energyParameters.regenCoefficient != null
				? energyParameters.regenCoefficient : GlobalVariables.EV_ENERGY_REGEN_COEFFICIENT;
	}

	// --- Battery level, thresholds and range ---
	// Charge is stored in kWh. The percentage setters convert using the current battery capacity.

	/** Battery energy in kWh. Use getSoC() for the fraction of capacity remaining. */
	public double getBatteryLevel() {
		return this.batteryLevel;
	}

	/** Return the remaining fraction of battery capacity. */
	public double getSoC() {
		return this.batteryLevel/this.batteryCapacity;
	}

	public void setBatteryLevel(double bt) {
		this.batteryLevel = Math.max(0.0, Math.min(1.0, bt / 100.0)) * this.batteryCapacity;
	}

	public void setBatteryCapacity(double bc) {
		this.batteryCapacity = bc;
	}

	public double getBatteryCapacity() {
		return this.batteryCapacity;
	}

	public void setLowerBatteryRechargeLevel(double bt) {
		this.lowerBatteryRechargeLevel_ = bt / 100.0 * this.batteryCapacity;
	}

	public void setHigherBatteryRechargeLevel(double bt) {
		this.higherBatteryRechargeLevel_ = bt / 100.0 * this.batteryCapacity;
	}

	public boolean hasEnoughBattery() {
		return this.batteryLevel > this.lowerBatteryRechargeLevel_;
	}

	// Unit: meters
	public boolean hasEnoughBattery(double distance) {
		return this.batteryLevel > distance/this.metersPerKwh;
	}

	// --- Mass and accumulated energy use ---

	public double getMass() {
		return 1.05 * mass; // 1.05 for compensating potential passengers and supplies
	}

	public double getLinkConsume() {
		return linkConsume;
	}

	/** Clear the per-road energy counter after logging a completed traversal. */
	public void resetLinkConsume() {
		this.linkConsume = 0;
	}

	public double getTripConsume() {
		return tripConsume;
	}

	public double getTotalConsume() {
		return totalConsume;
	}

	// --- Charging state and snapshot access ---

	public boolean isOnChargingRoute() { return this.onChargingRoute_; }
	public void setOnChargingRoute(boolean v) { this.onChargingRoute_ = v; }
	public int getStateBeforeCharging() { return this.stateBeforeCharging_; }
	public void setStateBeforeCharging(int v) { this.stateBeforeCharging_ = v; }
	public int getChargerType() { return this.chargerType_; }
	public void setChargerType(int v) { this.chargerType_ = v; }
	public void setTotalConsume(double v) { this.totalConsume = v; }
	public void setTripConsume(double v) { this.tripConsume = v; }
	public void setLinkConsume(double v) { this.linkConsume = v; }
	public double getMass_() { return this.mass; }
	public void setMass_(double v) { this.mass = v; }
	public double getLowerRechargeLevel() { return this.lowerBatteryRechargeLevel_; }
	public double getHigherRechargeLevel() { return this.higherBatteryRechargeLevel_; }
	public void setLowerRechargeLevel(double v) { this.lowerBatteryRechargeLevel_ = v; }
	public void setHigherRechargeLevel(double v) { this.higherBatteryRechargeLevel_ = v; }
	public double getMetersPerKwh() { return this.metersPerKwh; }
	public void setMetersPerKwh(double v) { this.metersPerKwh = v; }

	/** Restore an absolute energy value in kWh. */
	public void setBatteryLevelDirectly(double v) { this.batteryLevel = v; }
	public int getChargingTime() { return this.chargingTime; }
	public int getChargingWaitingTime() { return this.chargingWaitingTime; }
	public void setChargingTime(int v) { this.chargingTime = v; }
	public void setChargingWaitingTime(int v) { this.chargingWaitingTime = v; }
	public double getInitialChargingState() { return this.initialChargingState; }
	public void setInitialChargingState(double v) { this.initialChargingState = v; }
}
