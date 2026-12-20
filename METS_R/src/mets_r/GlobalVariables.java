package mets_r;

import java.util.Random;

/**
 * Central location for any useful variables (e.g. filenames).
 * 
 * @author Nick Malleson
 * @author Samiul Hasan (SH)
 * @author Xianyuan Zhan
 * @author Xinwu Qian
 * @author Hemant Gehlot
 * Above are the authors for A-RESCUE 1.0 and 2.0
 * @author Zengxiang Lei
 * @author Jiawei Xue
 */

/*
 * How to use Config File (Data.properties in config folder)
 * All the value of global variables are reading from the config file (Data.properties), and all data retrieved from the config file is string type.
 * To add a new global variable: 
 * 1. Define the variable's name and value in the Data.properties
 * 2. Adding corresponding global variable in the GlobalVariables.java
 * e.g.: To add int type new variable "test", first give value for test in Data.properties, as
 * 		 test = 0.5
 * 		 Then, create corresponding declaration for variable test, as
 * 		 public static int test = Integer.valueOf(loadConfig("test"))
 * The loadConfig method is used to load property's value from the config file, and data type transform is required. Useful transform method is list below:
 * To integer: Integer.valueOf(String s)
 * To Float: Float.valueOf(String s)
 * To Double: Double.valueOf(String s)
 * To Boolean: Boolean.valueOf(String s)
 * to single char: .atChar(0), e.g.: public static char whosRunning = loadConfig("whosRunning").charAt(0);
 * 
 * Note: 1. The value for each property in Config File should only include numeric data or string, such content of "/", "0.05f", "0.05 " cannot be reconized
 *       2. To add comment in any content, use "#", instead of "//" or "/*...". e.g. : "#Input Files"
 */

import java.io.FileInputStream;
import java.io.IOException;
import java.util.Properties;

public class GlobalVariables {
	public static Properties config;
	// Loading properties from configuration files, initialized used in ARESCUE
	// credit to Xianyuan Zhan and Christopher Thompson.
	private static String loadConfig(String property) {
		if (config == null) {
			config = new Properties();
			try (var input = new FileInputStream("data/Data.properties")) {
				config.load(input);
			} catch (IOException ex) {
				throw new IllegalStateException("Cannot read data/Data.properties in " + System.getProperty("user.dir"), ex);
			}
		}
		String value = config.getProperty(property);
		return value == null ? null : value.trim();
	}

	private static boolean loadBooleanConfig(String property, boolean defaultValue) {
		String value = loadConfig(property);
		return value == null ? defaultValue : Boolean.parseBoolean(value.trim());
	}

	private static int loadIntConfig(String property, int defaultValue) {
		String value = loadConfig(property);
		return value == null || value.trim().isEmpty()
				? defaultValue : Integer.valueOf(value.trim());
	}
	
	private static double loadDoubleConfig(String property, double defaultValue) {
		String value = loadConfig(property);
		return value == null || value.trim().isEmpty()
				? defaultValue : Double.valueOf(value.trim());
	}

	private static int loadSecondsAsTicks(String property, int defaultSeconds) {
		double seconds = loadDoubleConfig(property, defaultSeconds);
		return Math.max(1, (int) Math.ceil(seconds / SIMULATION_STEP_SIZE));
	}

	// Whether the simulation is ran in the synchronized mode
	public static boolean SYNCHRONIZED = loadBooleanConfig("SYNCHRONIZED", false);
	
	public static boolean ENABLE_NETWORK = loadBooleanConfig("ENABLE_NETWORK", true);

	public static void validateNetworkConfiguration() {
		if (SYNCHRONIZED && !ENABLE_NETWORK) {
			throw new IllegalStateException(
					"Invalid configuration: SYNCHRONIZED=true requires ENABLE_NETWORK=true");
		}
	}
	
	
	// Whether the simulation is ran with V2X enabled
	public static boolean V2X = loadBooleanConfig("V2X", false);
	
	/* Simulation setup */
	public static int RANDOM_SEED = Integer
			.valueOf(loadConfig("RANDOM_SEED"));
	public static Random RandomGenerator = new Random(RANDOM_SEED);
	
	public static float SIMULATION_STEP_SIZE = Float.valueOf(loadConfig("SIMULATION_STEP_SIZE"));
	/** Comfortable lateral acceleration used for geometry-derived roundabout speed caps (m/s^2). */
	public static double ROUNDABOUT_LATERAL_ACCELERATION = loadDoubleConfig("ROUNDABOUT_LATERAL_ACCELERATION", 2.5);
	
	public static int SIMULATION_ZONE_REFRESH_INTERVAL = (int) (Integer
			.valueOf(loadConfig("SIMULATION_ZONE_REFRESH_INTERVAL"))/SIMULATION_STEP_SIZE);
	public static int SIMULATION_DEMAND_REFRESH_INTERVAL = (int) (Integer
			.valueOf(loadConfig("SIMULATION_DEMAND_REFRESH_INTERVAL"))/SIMULATION_STEP_SIZE);
	public static int SIMULATION_SPEED_REFRESH_INTERVAL = (int) (Integer
			.valueOf(loadConfig("SIMULATION_SPEED_REFRESH_INTERVAL"))/SIMULATION_STEP_SIZE);
	public static int SIMULATION_CHARGING_STATION_REFRESH_INTERVAL = (int) (Integer
			.valueOf(loadConfig("SIMULATION_CHARGING_STATION_REFRESH_INTERVAL"))/SIMULATION_STEP_SIZE);
	public static int SIMULATION_RH_MATCHING_WINDOW = (int) (Integer
			.valueOf(loadConfig("SIMULATION_RH_MATCHING_WINDOW")) / SIMULATION_STEP_SIZE);
	public static int SIMULATION_RH_MAX_CRUISING_TIME = (int) (Integer
			.valueOf(loadConfig("SIMULATION_RH_MAX_CRUISING_TIME")) / SIMULATION_STEP_SIZE);

	public static int SIMULATION_STOP_TIME = (int) (60 * Integer.valueOf(loadConfig("SIMULATION_STOP_TIME"))
			/ SIMULATION_STEP_SIZE);
	
	public static int SIMULATION_SIGNAL_REFRESH_INTERVAL = SIMULATION_STEP_SIZE>1? 1: (int) (1 / SIMULATION_STEP_SIZE);
	
	public static boolean DEMAND_DIFFUSION = Boolean.valueOf(loadConfig("DEMAND_DIFFUSION"));
	
	// When true, the corresponding built-in simulation logic is bypassed so an
	// external Control API can take over that responsibility.
	public static boolean DISPATCHING_CONTROLLED_BY_CONTROL_APIS = Boolean.valueOf(loadConfig("DISPATCHING_CONTROLLED_BY_CONTROL_APIS"));
	public static boolean REPOSITIONING_CONTROLLED_BY_CONTROL_APIS = Boolean.valueOf(loadConfig("REPOSITIONING_CONTROLLED_BY_CONTROL_APIS"));
	public static boolean CHARGING_CONTROLLED_BY_CONTROL_APIS = Boolean.valueOf(loadConfig("CHARGING_CONTROLLED_BY_CONTROL_APIS"));
	
	public static int HOUR_OF_DEMAND = (int) Math.ceil(SIMULATION_STOP_TIME / (SIMULATION_DEMAND_REFRESH_INTERVAL + 0.0));
	public static int HOUR_OF_SPEED = (int) Math.ceil(SIMULATION_STOP_TIME / (SIMULATION_SPEED_REFRESH_INTERVAL + 0.0));
	
	// Road Network
	public static String ROADS_SHAPEFILE = loadConfig("ROADS_SHAPEFILE");
	public static String ROADS_CSV = loadConfig("ROADS_CSV");
	public static String LANES_SHAPEFILE = loadConfig("LANES_SHAPEFILE");
	public static String LANES_CSV = loadConfig("LANES_CSV");
	public static String NETWORK_FILE = loadConfig("NETWORK_FILE");
	
	public static String ZONES_SHAPEFILE = loadConfig("ZONES_SHAPEFILE");
	public static String ZONES_CSV = loadConfig("ZONES_CSV");
	public static String CHARGER_SHAPEFILE = loadConfig("CHARGER_SHAPEFILE");
	public static String CHARGER_CSV = loadConfig("CHARGER_CSV");

	public static double INITIAL_X = Double.valueOf(loadConfig("INITIAL_X"));
	public static double INITIAL_Y = Double.valueOf(loadConfig("INITIAL_Y"));
	
	// Background traffic
	public static String BT_EVENT_FILE = loadConfig("BT_EVENT_FILE");
	public static String BT_STD_FILE = loadConfig("BT_STD_FILE");
	// Zero-based hourly column used at logical simulation tick 0.
	public static int BT_START_HOUR = loadIntConfig("BT_START_HOUR", 0);

	/**
	 * Re-read only the background-traffic settings from Data.properties.
	 *
	 * Snapshot loading replaces Data.properties after this class has already been
	 * initialized, so clearing the Properties cache alone does not update these
	 * static fields. Keeping this reload targeted avoids unexpectedly changing
	 * unrelated runtime configuration during a fast restore.
	 */
	public static void reloadBackgroundTrafficConfig() {
		BT_EVENT_FILE = loadConfig("BT_EVENT_FILE");
		BT_STD_FILE = loadConfig("BT_STD_FILE");
		BT_START_HOUR = loadIntConfig("BT_START_HOUR", 0);
	}

	/**
	 * Re-read every setting that determines rebuilt network facilities or
	 * connector conflict topology. Snapshot load calls this only on the full
	 * rebuild path; fast restore deliberately keeps the already-built facilities.
	 */
	public static void reloadNetworkConfig() {
		config = null;
		ROADS_SHAPEFILE = loadConfig("ROADS_SHAPEFILE");
		ROADS_CSV = loadConfig("ROADS_CSV");
		LANES_SHAPEFILE = loadConfig("LANES_SHAPEFILE");
		LANES_CSV = loadConfig("LANES_CSV");
		NETWORK_FILE = loadConfig("NETWORK_FILE");
		ZONES_SHAPEFILE = loadConfig("ZONES_SHAPEFILE");
		ZONES_CSV = loadConfig("ZONES_CSV");
		CHARGER_SHAPEFILE = loadConfig("CHARGER_SHAPEFILE");
		CHARGER_CSV = loadConfig("CHARGER_CSV");
		INITIAL_X = Double.valueOf(loadConfig("INITIAL_X"));
		INITIAL_Y = Double.valueOf(loadConfig("INITIAL_Y"));
		ENABLE_INTERSECTION_SWEPT_COLLISION_CHECK =
				loadBooleanConfig("ENABLE_INTERSECTION_SWEPT_COLLISION_CHECK", true);
		STREET_SPEED = Float.valueOf(loadConfig("STREET_SPEED"));
		HIGHWAY_SPEED = Float.valueOf(loadConfig("HIGHWAY_SPEED"));
		BRIDGE_SPEED = Float.valueOf(loadConfig("BRIDGE_SPEED"));
		TUNNEL_SPEED = Float.valueOf(loadConfig("TUNNEL_SPEED"));
		DRIVEWAY_SPEED = Float.valueOf(loadConfig("DRIVEWAY_SPEED"));
		RAMP_SPEED = Float.valueOf(loadConfig("RAMP_SPEED"));
		UTURN_SPEED = Float.valueOf(loadConfig("UTURN_SPEED"));
	}

	public static void restoreBackgroundTrafficConfig(String eventFile, String stdFile, int startHour) {
		if (startHour < 0) {
			throw new IllegalArgumentException("BT_START_HOUR must be non-negative: " + startHour);
		}
		BT_EVENT_FILE = eventFile;
		BT_STD_FILE = stdFile;
		BT_START_HOUR = startHour;
	}

	// Travel demand
	public static String EV_DEMAND_FILE = loadConfig("EV_DEMAND_FILE");
	public static String GV_DEMAND_FILE = loadConfig("GV_DEMAND_FILE");
	public static String EV_CHARGING_PREFERENCE = loadConfig("EV_CHARGING_PREFERENCE");
	
	public static String RH_DEMAND_FILE = loadConfig("RH_DEMAND_FILE");
	public static String RH_WAITING_TIME = loadConfig("RH_WAITING_TIME");
	public static String RH_SHARE_PERCENTAGE = loadConfig("RH_SHARE_PERCENTAGE");
	public static boolean RH_DEMAND_SHARABLE = loadBooleanConfig("RH_DEMAND_SHARABLE", false);
	public static double RH_DEMAND_FACTOR = Double.valueOf(loadConfig("RH_DEMAND_FACTOR"));
	
	// Default bus schedule
	public static String BUS_SCHEDULE = loadConfig("BUS_SCHEDULE");

	// Number of vehicles
	public static int NUM_OF_EV = Integer.valueOf(loadConfig("NUM_OF_EV"));
	public static int NUM_OF_BUS = Integer.valueOf(loadConfig("NUM_OF_BUS"));
	
	// EV batteries
	public static int EV_BATTERY = Integer.valueOf(loadConfig("EV_BATTERY"));
	public static int TAXI_BATTERY = Integer.valueOf(loadConfig("TAXI_BATTERY"));
	public static int BUS_BATTERY = Integer.valueOf(loadConfig("BUS_BATTERY"));

	// EV energy-consumption model parameters
	public static double EV_MASS = Double.valueOf(loadConfig("EV_MASS"));
	public static double TAXI_MASS = Double.valueOf(loadConfig("TAXI_MASS"));
	public static double BUS_MASS = Double.valueOf(loadConfig("BUS_MASS"));
	public static double EV_METERS_PER_KWH = Double.valueOf(loadConfig("EV_METERS_PER_KWH"));
	public static double TAXI_METERS_PER_KWH = Double.valueOf(loadConfig("TAXI_METERS_PER_KWH"));
	public static double BUS_METERS_PER_KWH = Double.valueOf(loadConfig("BUS_METERS_PER_KWH"));
	public static double EV_ENERGY_GRAVITY = Double.valueOf(loadConfig("EV_ENERGY_GRAVITY"));
	public static double EV_ENERGY_AIR_DENSITY = Double.valueOf(loadConfig("EV_ENERGY_AIR_DENSITY"));
	public static double EV_ENERGY_FRONTAL_AREA = Double.valueOf(loadConfig("EV_ENERGY_FRONTAL_AREA"));
	public static double EV_ENERGY_DRAG_COEFFICIENT = Double.valueOf(loadConfig("EV_ENERGY_DRAG_COEFFICIENT"));
	public static double EV_ENERGY_ROLLING_COEFFICIENT = Double.valueOf(loadConfig("EV_ENERGY_ROLLING_COEFFICIENT"));
	public static double EV_ENERGY_ROLLING_C1 = Double.valueOf(loadConfig("EV_ENERGY_ROLLING_C1"));
	public static double EV_ENERGY_ROLLING_C2 = Double.valueOf(loadConfig("EV_ENERGY_ROLLING_C2"));
	public static double EV_ENERGY_MOTOR_EFFICIENCY = Double.valueOf(loadConfig("EV_ENERGY_MOTOR_EFFICIENCY"));
	public static double EV_ENERGY_GEAR_EFFICIENCY = Double.valueOf(loadConfig("EV_ENERGY_GEAR_EFFICIENCY"));
	public static double EV_ENERGY_AUXILIARY_POWER = Double.valueOf(loadConfig("EV_ENERGY_AUXILIARY_POWER"));
	public static double EV_ENERGY_REGEN_COEFFICIENT = Double.valueOf(loadConfig("EV_ENERGY_REGEN_COEFFICIENT"));
	public static double BUS_ENERGY_FRONTAL_AREA = Double.valueOf(loadConfig("BUS_ENERGY_FRONTAL_AREA"));
	public static double BUS_ENERGY_DRAG_COEFFICIENT = Double.valueOf(loadConfig("BUS_ENERGY_DRAG_COEFFICIENT"));
	public static double BUS_ENERGY_AUXILIARY_POWER = Double.valueOf(loadConfig("BUS_ENERGY_AUXILIARY_POWER"));

	/* Operation Options */
	public static boolean K_SHORTEST_PATH = Boolean.valueOf(loadConfig("K_SHORTEST_PATH"));
	public static boolean PROACTIVE_RELOCATION = Boolean.valueOf(loadConfig("PROACTIVE_RELOCATION"));

	// Vehicle charging
	public static boolean PROACTIVE_CHARGING = Boolean.valueOf(loadConfig("PROACTIVE_CHARGING"));
	public static double RECHARGE_LEVEL_LOW = Double.valueOf(loadConfig("RECHARGE_LEVEL_LOW"));
	public static double RECHARGE_LEVEL_HIGH = Double.valueOf(loadConfig("RECHARGE_LEVEL_HIGH"));
	public static double TAXI_RECHARGE_LEVEL_LOW = Double.valueOf(loadConfig("TAXI_RECHARGE_LEVEL_LOW"));
	public static double TAXI_RECHARGE_LEVEL_HIGH = Double.valueOf(loadConfig("TAXI_RECHARGE_LEVEL_HIGH"));
	public static double BUS_RECHARGE_LEVEL_LOW = Double.valueOf(loadConfig("BUS_RECHARGE_LEVEL_LOW"));
	public static double BUS_RECHARGE_LEVEL_HIGH = Double.valueOf(loadConfig("BUS_RECHARGE_LEVEL_HIGH"));
	
	
	/* Network Partitioning */
	public static boolean MULTI_THREADING = Boolean.valueOf(loadConfig("MULTI_THREADING"));
	public static boolean ACTIVE_ROAD_STEPPING = Boolean.valueOf(loadConfig("ACTIVE_ROAD_STEPPING"));
	public static boolean ENABLE_INTERSECTION_SWEPT_COLLISION_CHECK =
			loadBooleanConfig("ENABLE_INTERSECTION_SWEPT_COLLISION_CHECK", true);
	// Load the number of partitions from the config file
	public static int N_Partition = Integer.valueOf(loadConfig("N_PARTITION"));
	public static int N_THREADS = Integer.valueOf(loadConfig("N_THREADS"));
	public static int SIMULATION_NETWORK_REFRESH_INTERVAL =
			loadSecondsAsTicks("SIMULATION_NETWORK_REFRESH_INTERVAL", 300);
	// Connector observations are less volatile and expensive to project. Refresh
	// their active/dirty set every five minutes of simulation time.
	public static int SIMULATION_CONNECTOR_TRAVEL_TIME_REFRESH_INTERVAL = Math.max(1,
			(int) Math.ceil(5.0 * 60.0 / SIMULATION_STEP_SIZE));
	public static int SIMULATION_PARTITION_REFRESH_INTERVAL = Integer
			.valueOf(loadConfig("SIMULATION_PARTITION_REFRESH_INTERVAL"));
	// Maximum network partitioning interval
	public static int SIMULATION_MAX_PARTITION_REFRESH_INTERVAL = Integer
			.valueOf(loadConfig("SIMULATION_MAX_PARTITION_REFRESH_INTERVAL"));
	// Threshold amount of vehicles that requires more frequent network partitioning
	public static int THRESHOLD_VEHICLE_NUMBER = Integer.valueOf(loadConfig("THRESHOLD_VEHICLE_NUMBER"));
	
	/* Data collection */
	public static boolean ENABLE_DATA_COLLECTION = Boolean.valueOf(loadConfig("ENABLE_DATA_COLLECTION"));
	public static boolean DEBUG_DATA_BUFFER = Boolean.valueOf(loadConfig("DEBUG_DATA_BUFFER"));
	public static int DATA_CLEANUP_REFRESH = Integer.valueOf(loadConfig("DATA_CLEANUP_REFRESH"));

	// Parameters for trajectory output cadence and the legacy JSON writer.
	public static boolean ENABLE_JSON_WRITE = Boolean.valueOf(loadConfig("ENABLE_JSON_WRITE"));
	public static String JSON_DEFAULT_FILENAME = loadConfig("JSON_DEFAULT_FILENAME");
	public static String JSON_DEFAULT_EXTENSION = loadConfig("JSON_DEFAULT_EXTENSION");
	public static String JSON_DEFAULT_PATH = loadConfig("JSON_DEFAULT_PATH");
	public static int JSON_TICKS_BETWEEN_TWO_RECORDS = Integer
			.valueOf(loadConfig("JSON_TICKS_BETWEEN_TWO_RECORDS"));
	public static int JSON_FREQ_RECORD_LINK_SNAPSHOT = Integer
			.valueOf(loadConfig("JSON_FREQ_RECORD_LINK_SNAPSHOT"));
	public static int JSON_BUFFER_REFRESH = Integer.valueOf(loadConfig("JSON_BUFFER_REFRESH"));
	public static int JSON_TICK_LIMIT_PER_FILE = Integer.valueOf(loadConfig("JSON_TICK_LIMIT_PER_FILE"));
	public static boolean ENABLE_TRAJECTORY_BINARY_WRITE = Boolean
			.valueOf(loadConfig("ENABLE_TRAJECTORY_BINARY_WRITE"));
	public static String TRAJECTORY_BINARY_DEFAULT_FILENAME = loadConfig("TRAJECTORY_BINARY_DEFAULT_FILENAME");
	public static String TRAJECTORY_BINARY_DEFAULT_EXTENSION = loadConfig("TRAJECTORY_BINARY_DEFAULT_EXTENSION");
	public static String TRAJECTORY_BINARY_DEFAULT_PATH = loadConfig("TRAJECTORY_BINARY_DEFAULT_PATH");
	public static int TRAJECTORY_BINARY_TICK_LIMIT_PER_FILE = Integer
			.valueOf(loadConfig("TRAJECTORY_BINARY_TICK_LIMIT_PER_FILE"));
	public static int TRAJECTORY_BINARY_COORD_SCALE = Integer
			.valueOf(loadConfig("TRAJECTORY_BINARY_COORD_SCALE"));
	
	// Parameters for aggregated report writer
	// Default true preserves the historical behavior for older property files.
	public static boolean ENABLE_AGGREGATE_WRITE = loadBooleanConfig("ENABLE_AGGREGATE_WRITE", true);
	public static String AGG_DEFAULT_PATH = loadConfig("AGG_DEFAULT_PATH");

	// Parameters for handling network connections to remote programs
	public static boolean DEBUG_NETWORK = Boolean.valueOf(loadConfig("DEBUG_NETWORK"));
	public static int NETWORK_BUFFER_RERESH = Integer.valueOf(loadConfig("NETWORK_BUFFER_REFRESH"));
	public static int NETWORK_STATUS_REFRESH = Integer.valueOf(loadConfig("NETWORK_STATUS_REFRESH"));
	public static int NETWORK_LISTEN_PORT = Integer.valueOf(loadConfig("NETWORK_LISTEN_PORT"));
	public static int NETWORK_MAX_MESSAGE_SIZE = Integer.valueOf(loadConfig("NETWORK_MAX_MESSAGE_SIZE"));
		
	// Displaying useful metrics
	public static boolean ENABLE_METRICS_DISPLAY = Boolean.valueOf(loadConfig("ENABLE_METRICS_DISPLAY"));
	public static int METRICS_DISPLAY_INTERVAL = Integer.valueOf(loadConfig("METRICS_DISPLAY_INTERVAL"));

	// Detailed nanosecond scheduler statistics are opt-in to avoid hot-path
	// timing and statistics allocations during normal execution.
	public static boolean ENABLE_SCHEDULER_PROFILING = loadBooleanConfig("ENABLE_SCHEDULER_PROFILING", false);
	
	/* Constants */
	// For primitive move
    public static double TRAVEL_PER_TURN = Double.valueOf(loadConfig("TRAVEL_PER_TURN"));
	
	// For searching nearby facilities
	public static double SEARCHING_BUFFER = Double.valueOf(loadConfig("SEARCHING_BUFFER")); 
	// For cruising nearby links
	public static double CRUISING_BUFFER = Double.valueOf(loadConfig("CRUISING_BUFFER")); 
    
	// Car following status
	public static int STATUS_REGIME_FREEFLOWING = 0x00000000; // 0
	public static int STATUS_REGIME_CARFOLLOWING = 0x00000080; // 128
	public static int STATUS_REGIME_EMERGENCY = 0x00000100; // 256
	
	// For car following and lane changing model selection
	public static String CAR_FOLLOWING_MODEL = loadConfig("CAR_FOLLOWING_MODEL").trim().toUpperCase();
	public static String LANE_CHANGING_MODEL = loadConfig("LANE_CHANGING_MODEL").trim().toUpperCase();

	// For the Herman car following model
	public static float ALPHA_DEC = Float.valueOf(loadConfig("ALPHA_DEC"));
	public static float BETA_DEC = Float.valueOf(loadConfig("BETA_DEC"));
	public static float GAMMA_DEC = Float.valueOf(loadConfig("GAMMA_DEC"));
	public static float ALPHA_ACC = Float.valueOf(loadConfig("ALPHA_ACC"));
	public static float BETA_ACC = Float.valueOf(loadConfig("BETA_ACC"));
	public static float GAMMA_ACC = Float.valueOf(loadConfig("GAMMA_ACC"));

	// SUMO Krauss car following model parameters
	public static double KRAUSS_TAU = Double.valueOf(loadConfig("KRAUSS_TAU"));
	public static double KRAUSS_SIGMA = Double.valueOf(loadConfig("KRAUSS_SIGMA"));
	public static double KRAUSS_MIN_GAP = Double.valueOf(loadConfig("KRAUSS_MIN_GAP"));
	public static double KRAUSS_DECEL = Double.valueOf(loadConfig("KRAUSS_DECEL"));
	public static double KRAUSS_APPARENT_DECEL = Double.valueOf(loadConfig("KRAUSS_APPARENT_DECEL"));
	public static double KRAUSS_EMERGENCY_DECEL = Double.valueOf(loadConfig("KRAUSS_EMERGENCY_DECEL"));
	public static double KRAUSS_ACTION_STEP_LENGTH = Double.valueOf(loadConfig("KRAUSS_ACTION_STEP_LENGTH"));

	// SUMO IDM car following model parameters
	public static double IDM_TAU = Double.valueOf(loadConfig("IDM_TAU"));
	public static double IDM_MIN_GAP = Double.valueOf(loadConfig("IDM_MIN_GAP"));
	public static double IDM_DECEL = Double.valueOf(loadConfig("IDM_DECEL"));
	public static double IDM_DELTA = Double.valueOf(loadConfig("IDM_DELTA"));
	public static double IDM_STEPPING = Double.valueOf(loadConfig("IDM_STEPPING"));

	// VISSIM Wiedemann 74 car following parameters
	public static double WIEDEMANN74_AX = Double.valueOf(loadConfig("WIEDEMANN74_AX"));
	public static double WIEDEMANN74_BX_ADD = Double.valueOf(loadConfig("WIEDEMANN74_BX_ADD"));
	public static double WIEDEMANN74_BX_MULT = Double.valueOf(loadConfig("WIEDEMANN74_BX_MULT"));
	public static double WIEDEMANN74_TAU = Double.valueOf(loadConfig("WIEDEMANN74_TAU"));
	public static double WIEDEMANN74_AX_STD = Double.valueOf(loadConfig("WIEDEMANN74_AX_STD"));
	public static double WIEDEMANN74_AX_RANGE = Double.valueOf(loadConfig("WIEDEMANN74_AX_RANGE"));
	public static double WIEDEMANN74_Z_MEAN = Double.valueOf(loadConfig("WIEDEMANN74_Z_MEAN"));
	public static double WIEDEMANN74_Z_STD = Double.valueOf(loadConfig("WIEDEMANN74_Z_STD"));
	public static double WIEDEMANN74_FOLLOWING_DISTANCE_FACTOR = Double.valueOf(loadConfig("WIEDEMANN74_FOLLOWING_DISTANCE_FACTOR"));
	public static double WIEDEMANN_JERK_LIMIT = Double.valueOf(loadConfig("WIEDEMANN_JERK_LIMIT"));

	// VISSIM Wiedemann 99 car following parameters
	public static double WIEDEMANN99_CC0 = Double.valueOf(loadConfig("WIEDEMANN99_CC0"));
	public static double WIEDEMANN99_CC1 = Double.valueOf(loadConfig("WIEDEMANN99_CC1"));
	public static double WIEDEMANN99_CC2 = Double.valueOf(loadConfig("WIEDEMANN99_CC2"));
	public static double WIEDEMANN99_CC3 = Double.valueOf(loadConfig("WIEDEMANN99_CC3"));
	public static double WIEDEMANN99_CC4 = Double.valueOf(loadConfig("WIEDEMANN99_CC4"));
	public static double WIEDEMANN99_CC5 = Double.valueOf(loadConfig("WIEDEMANN99_CC5"));
	public static double WIEDEMANN99_CC6 = Double.valueOf(loadConfig("WIEDEMANN99_CC6"));
	public static double WIEDEMANN99_CC7 = Double.valueOf(loadConfig("WIEDEMANN99_CC7"));
	public static double WIEDEMANN99_CC8 = Double.valueOf(loadConfig("WIEDEMANN99_CC8"));
	public static double WIEDEMANN99_CC9 = Double.valueOf(loadConfig("WIEDEMANN99_CC9"));
	public static double WIEDEMANN99_Z_MEAN = Double.valueOf(loadConfig("WIEDEMANN99_Z_MEAN"));
	public static double WIEDEMANN99_Z_STD = Double.valueOf(loadConfig("WIEDEMANN99_Z_STD"));
	
	// For K_SHORTEST_PATH
	public static int K_VALUE = Integer.valueOf(loadConfig("K_VALUE"));
	public static double THETA_LOGIT = Double.valueOf(loadConfig("THETA_LOGIT"));
	
	// For global variables of the adaptive network weighting
	public static int PART_ALPHA = Integer.valueOf(loadConfig("PART_ALPHA"));
	public static int PART_BETA = Integer.valueOf(loadConfig("PART_BETA"));
	public static int PART_GAMMA = Integer.valueOf(loadConfig("PART_GAMMA"));
	
	// Number of times that the partition interval is larger than the network
	// refresh interval
	public static int PART_REFRESH_MULTIPLIER = (int) (SIMULATION_PARTITION_REFRESH_INTERVAL
			/ SIMULATION_NETWORK_REFRESH_INTERVAL);
	public static boolean SIMULATION_MULTIPLE_DEMAND_INPUTS = Boolean
			.valueOf(loadConfig("SIMULATION_MULTIPLE_DEMAND_INPUTS"));// If this is true then we input multiple demand
																		// files for batch runs, else we run single
	// Number of future road segments to be considered in counting shadow vehicles
	public static int N_SHADOW = Integer.valueOf(loadConfig("N_SHADOW"));
	
	// For microscopic vehicle movement
	public static double MIN_LEAD = Float.valueOf(loadConfig("MIN_LEAD"));; // (m/sec)
	public static double MIN_LAG = Float.valueOf(loadConfig("MIN_LAG"));; // (m/sec)
	public static float DEFAULT_VEHICLE_WIDTH = Float.valueOf(loadConfig("DEFAULT_VEHICLE_WIDTH")); // meters
	public static float DEFAULT_VEHICLE_LENGTH = Float.valueOf(loadConfig("DEFAULT_VEHICLE_LENGTH")); // meters
	public static float NO_LANECHANGING_LENGTH = Float.valueOf(loadConfig("NO_LANECHANGING_LENGTH")); // meters
	public static float LANE_WIDTH = Float.valueOf(loadConfig("LANE_WIDTH"));
	public static double LANE_CHANGE_LATERAL_SPEED = loadDoubleConfig("LANE_CHANGE_LATERAL_SPEED", 1.0);
	// Metres of forward progress past an ambiguous COSIM segment boundary.
	public static double COSIM_SEGMENT_HYSTERESIS = loadDoubleConfig("COSIM_SEGMENT_HYSTERESIS", 0.05);
	public static double LANE_CHANGE_MIN_DURATION = loadDoubleConfig("LANE_CHANGE_MIN_DURATION", 1.0);
	public static float LANE_CHANGING_PROB_PART1 = Float.valueOf(loadConfig("LANE_CHANGING_PROB_PART1"));
	public static float LANE_CHANGING_PROB_PART2 = Float.valueOf(loadConfig("LANE_CHANGING_PROB_PART2"));
	public static float H_UPPER = Float.valueOf(loadConfig("H_UPPER"));
	public static float H_LOWER = Float.valueOf(loadConfig("H_LOWER"));
	public static double FLT_INF = Float.MAX_VALUE;
	public static double FLT_EPSILON = 1.0 / FLT_INF;
	
	public static double STREET_SPEED = Float.valueOf(loadConfig("STREET_SPEED")); // mph
	public static double HIGHWAY_SPEED = Float.valueOf(loadConfig("HIGHWAY_SPEED")); // mph
	public static double BRIDGE_SPEED = Float.valueOf(loadConfig("BRIDGE_SPEED")); // mph
	public static double TUNNEL_SPEED = Float.valueOf(loadConfig("TUNNEL_SPEED")); // mph
	public static double DRIVEWAY_SPEED = Float.valueOf(loadConfig("DRIVEWAY_SPEED")); // mph
	public static double RAMP_SPEED = Float.valueOf(loadConfig("RAMP_SPEED")); // mph
	public static double UTURN_SPEED = Float.valueOf(loadConfig("UTURN_SPEED")); // mph
	
	// Parameters for Ahmed (1999) mandatory lane changing
	public static double betaLeadMLC01 = Float.valueOf(loadConfig("betaLeadMLC01"));
	public static double betaLeadMLC02 = Float.valueOf(loadConfig("betaLeadMLC02"));
	public static double betaLagMLC01 = Float.valueOf(loadConfig("betaLagMLC01"));
	public static double betaLagMLC02 = Float.valueOf(loadConfig("betaLagMLC02"));
	public static double MLCgamma = Float.valueOf(loadConfig("MLCgamma"));;
	public static double critDisFraction = Float.valueOf(loadConfig("critDisFraction"));
	
	// Parameters for Ahmed (1999) discretionary lane changing
	public static double betaLeadDLC01 = Float.valueOf(loadConfig("betaLeadDLC01"));
	public static double betaLeadDLC02 = Float.valueOf(loadConfig("betaLeadDLC02"));
	public static double betaLagDLC01 = Float.valueOf(loadConfig("betaLagDLC01"));
	public static double betaLagDLC02 = Float.valueOf(loadConfig("betaLagDLC02"));
	public static double minLeadDLC = Float.valueOf(loadConfig("minLeadDLC"));
	public static double minLagDLC = Float.valueOf(loadConfig("minLagDLC"));
	
	// SUMO LC2013 lane changing parameters
	public static double LC2013_STRATEGIC_PARAM = Double.valueOf(loadConfig("LC2013_STRATEGIC_PARAM"));
	public static double LC2013_COOPERATIVE_PARAM = Double.valueOf(loadConfig("LC2013_COOPERATIVE_PARAM"));
	public static double LC2013_SPEED_GAIN_PARAM = Double.valueOf(loadConfig("LC2013_SPEED_GAIN_PARAM"));
	public static double LC2013_KEEP_RIGHT_PARAM = Double.valueOf(loadConfig("LC2013_KEEP_RIGHT_PARAM"));
	public static double LC2013_LOOKAHEAD_TIME = Double.valueOf(loadConfig("LC2013_LOOKAHEAD_TIME"));
	public static double LC2013_STRATEGIC_LOOKAHEAD = Double.valueOf(loadConfig("LC2013_STRATEGIC_LOOKAHEAD"));
	public static double LC2013_LOOKAHEAD_LEFT = Double.valueOf(loadConfig("LC2013_LOOKAHEAD_LEFT"));
	public static double LC2013_HEADWAY_TIME = Double.valueOf(loadConfig("LC2013_HEADWAY_TIME"));
	public static double LC2013_ASSERTIVE = Double.valueOf(loadConfig("LC2013_ASSERTIVE"));
	public static double LC2013_IMPATIENCE = Double.valueOf(loadConfig("LC2013_IMPATIENCE"));
	public static double LC2013_MIN_GAP_LAT = Double.valueOf(loadConfig("LC2013_MIN_GAP_LAT"));
	public static double LC2013_SAFE_DECEL = Double.valueOf(loadConfig("LC2013_SAFE_DECEL"));
	public static double LC2013_SPEED_GAIN_THRESHOLD = Double.valueOf(loadConfig("LC2013_SPEED_GAIN_THRESHOLD"));
	public static double LC2013_SPEED_GAIN_RIGHT = Double.valueOf(loadConfig("LC2013_SPEED_GAIN_RIGHT"));
	public static double LC2013_SPEED_GAIN_LOOKAHEAD = Double.valueOf(loadConfig("LC2013_SPEED_GAIN_LOOKAHEAD"));
	public static double LC2013_SPEED_GAIN_REMAIN_TIME = Double.valueOf(loadConfig("LC2013_SPEED_GAIN_REMAIN_TIME"));
	public static double LC2013_SPEED_GAIN_URGENCY = Double.valueOf(loadConfig("LC2013_SPEED_GAIN_URGENCY"));
	public static double LC2013_KEEP_RIGHT_ACCEPTANCE_TIME = Double.valueOf(loadConfig("LC2013_KEEP_RIGHT_ACCEPTANCE_TIME"));
	public static double LC2013_COOPERATIVE_SPEED = Double.valueOf(loadConfig("LC2013_COOPERATIVE_SPEED"));
	public static double LC2013_REGULATORY_PARAM = Double.valueOf(loadConfig("LC2013_REGULATORY_PARAM"));

	// Parameters for mode split
	public static double BUS_TICKET_PRICE = Double.valueOf(loadConfig("BUS_TICKET_PRICE"));
	public static double MS_ALPHA = Double.valueOf(loadConfig("MS_ALPHA"));
	public static double MS_BETA = Double.valueOf(loadConfig("MS_BETA"));
	public static double BASE_PRICE_TAXI = Double.valueOf(loadConfig("BASE_PRICE_TAXI"));
	public static double INITIAL_PRICE_TAXI = Double.valueOf(loadConfig("INITIAL_PRICE_TAXI"));
	public static double TAXI_BASE = Double.valueOf(loadConfig("TAXI_BASE"));
	public static double BUS_BASE = Double.valueOf(loadConfig("BUS_BASE"));
	
	// Parameters for charging station
	public static double CHARGING_TAPER_START_SOC;
	public static double CHARGING_TARGET_SOC;
	static {
		reloadChargingConfig();
	}

	/** Read both fractions together at startup and when a snapshot replaces Data.properties. */
	public static void reloadChargingConfig() {
		restoreChargingConfig(loadDoubleConfig("CHARGING_TAPER_START_SOC", 0.8),
				loadDoubleConfig("CHARGING_TARGET_SOC", 0.9));
	}

	static void restoreChargingConfig(double taper, double target) {
		if (!(taper >= 0.0 && taper <= 1.0)) {
			throw new IllegalArgumentException("CHARGING_TAPER_START_SOC must be in [0, 1]: " + taper);
		}
		if (!(target > 0.0 && target <= 1.0)) {
			throw new IllegalArgumentException("CHARGING_TARGET_SOC must be in (0, 1]: " + target);
		}
		CHARGING_TAPER_START_SOC = taper;
		CHARGING_TARGET_SOC = target;
	}

	public static double CHARGING_SPEED_L2 = Double.valueOf(loadConfig("CHARGING_SPEED_L2"));
	public static double CHARGING_SPEED_DCFC = Double.valueOf(loadConfig("CHARGING_SPEED_DCFC"));
	public static double CHARGING_SPEED_BUS = Double.valueOf(loadConfig("CHARGING_SPEED_BUS"));
	
	public static double CHARGING_FEE_L2 = Double.valueOf(loadConfig("CHARGING_FEE_L2"));
	public static double CHARGING_FEE_DCFC = Double.valueOf(loadConfig("CHARGING_FEE_DCFC"));
	
	public static double CHARGING_UTILITY_C0 = Double.valueOf(loadConfig("CHARGING_UTILITY_C0"));
	public static double CHARGING_UTILITY_C1 = Double.valueOf(loadConfig("CHARGING_UTILITY_C1"));
	public static double CHARGING_UTILITY_ALPHA = Double.valueOf(loadConfig("CHARGING_UTILITY_ALPHA"));
	public static double CHARGING_UTILITY_BETA = Double.valueOf(loadConfig("CHARGING_UTILITY_BETA"));
	public static double CHARGING_UTILITY_GAMMA = Double.valueOf(loadConfig("CHARGING_UTILITY_GAMMA"));
	
	
	// Addressing the gridlock in the parallel mode
	public static int MAX_ROAD_TRAVERSAL_PATIENCE = (int) (Integer
			.valueOf(loadConfig("MAX_ROAD_TRAVERSAL_PATIENCE"))/SIMULATION_STEP_SIZE);
	public static boolean DEBUG_STUCK_VEHICLE = Boolean.valueOf(loadConfig("DEBUG_STUCK_VEHICLE"));
	public static int DEBUG_STUCK_VEHICLE_MIN_TIME = (int) (Integer
			.valueOf(loadConfig("DEBUG_STUCK_VEHICLE_MIN_TIME"))/SIMULATION_STEP_SIZE);
	public static int DEBUG_STUCK_VEHICLE_LOG_INTERVAL = (int) (Integer
			.valueOf(loadConfig("DEBUG_STUCK_VEHICLE_LOG_INTERVAL"))/SIMULATION_STEP_SIZE);
}
