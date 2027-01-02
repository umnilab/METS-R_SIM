package mets_r;

import java.util.LinkedHashMap;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import mets_r.behavior.Behaviors;
import mets_r.routing.RoadEdge;
import mets_r.routing.SimWeightedGraph;
import mets_r.runtime.ModelContext;
import mets_r.spatial.Geography;
import mets_r.communication.BSMDataStream;
import mets_r.communication.Connection;
import mets_r.communication.ConnectionManager;
import mets_r.communication.ControlMessageHandler;
import mets_r.communication.KafkaDataStreamProducer;
import mets_r.communication.StepMessageHandler;
import mets_r.communication.SimulationEventJournal;
import mets_r.data.input.BackgroundTraffic;
import mets_r.data.input.BusSchedule;
import mets_r.data.input.SumoXML;
import mets_r.data.input.TravelDemand;
import mets_r.data.output.*;
import mets_r.facility.*;
import mets_r.mobility.*;

/** Standalone simulator entry point and single-run lifecycle. */
public class ContextCreator {
	// --- Constants and shared references ---

	private static final int PRE_START_TICK = -1;

	// Synchronization shared by the scheduler and controller threads
	private static final Object stepCommandLock = new Object();
	private static final ConcurrentLinkedQueue<BoundaryTask<?>> boundaryTasks = new ConcurrentLinkedQueue<BoundaryTask<?>>();

	public static final Logger logger = LogManager.getLogger(ContextCreator.class);
	public static final StepMessageHandler stepHandler = new StepMessageHandler();
	public static final ControlMessageHandler controlHandler = new ControlMessageHandler();

	// Periodic aggregate and console metrics do not depend on trajectory collection.
	public static final MetricsReporter metricsReporter = new MetricsReporter();

	// --- Private fields ---

	private static ModelContext<Object> mainContext = new ModelContext<>();
	private static volatile Thread ownerThread;
	private static int agentID = 0; // Used to generate unique agent id
	private static volatile long runEpoch = 0L;
	private static SnapshotUtil.SimulationSnapshot initialSnapshot = null;

	// Only the simulation thread advances the physical clock.
	private static volatile int physicalTick = PRE_START_TICK;
	private static volatile TickSchedule schedule;
	private static volatile boolean stopRequested;
	private static boolean finished;
	private static boolean bootstrapPending;
	private static boolean readyPending;

	// Synchronized stepping and controller diagnostics
	private static volatile int nextStepTargetTick = Integer.MIN_VALUE;
	private static volatile boolean schedulerAtStepGate = false;
	private static volatile long lastStepGateEnterMs = 0;
	private static volatile long lastStepGateReleaseMs = 0;
	private static volatile int lastStepGateTick = Integer.MIN_VALUE;
	private static volatile long stepGateLoopCount = 0;
	private static volatile long lastStepGateLoopMs = 0;
	private static volatile long lastStepCommandMs = 0;
	private static volatile int lastStepCommandRequestTick = Integer.MIN_VALUE;
	private static volatile int lastStepCommandAcceptedNum = 0;

	// Network refresh timings and counts
	private static volatile long roadNetworkRefreshNanos = 0L;
	private static volatile long freeFlowRefreshNanos = 0L;
	private static volatile long roadNetworkRefreshCount = 0L;
	private static volatile long freeFlowRefreshCount = 0L;

	// --- Public fields ---

	public static double start_time; // Start time of the simulation
	public static BackgroundTraffic background_traffic;
	public static TravelDemand travel_demand;
	public static BusSchedule bus_schedule;
	public static MetisPartition partitioner;
	public static ThreadedScheduler tscheduler;

	// Simulation contexts
	public static CityContext cityContext;
	public static VehicleContext vehicleContext;
	public static DataCollectionContext dataContext;

	// Controller connections and output
	public static ConnectionManager manager;
	public static volatile Connection connection = null;
	public static KafkaDataStreamProducer kafkaManager;
	public static DataCollector dataCollector;
	public static AggregatedLogger agg_logger;

	// Roads currently under external control
	public static LinkedHashMap<String, Road> coSimRoads = new LinkedHashMap<String, Road>();

	// The controller can pause the clock between completed ticks.
	public static volatile int waitNextStepCommand = GlobalVariables.SYNCHRONIZED?0:-1;

	/** Number of completed synchronized ticks, including tick zero. */
	public static volatile long completedTickCount = 0;

	// Snapshots store this offset so a load can rebase the logical clock.
	public static volatile int initTick = 0;

	// --- Startup and simulation contexts ---

	/** Initialize from data/Data.properties in the process working directory. */
	public static void main(String[] args) {
		CountDownLatch closed = new CountDownLatch(1);
		Thread shutdown = new Thread(() -> {
			end();
			try {
				// Keep the owner thread alive long enough to drain output on SIGTERM.
				if (!closed.await(30, TimeUnit.SECONDS)) logger.warn("Shutdown timed out waiting for output");
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		}, "simulation-shutdown");
		Runtime.getRuntime().addShutdownHook(shutdown);
		int exitCode = 0;
		try {
			ContextCreator simulation = new ContextCreator();
			simulation.build(new ModelContext<>("METS_R"));
			while (simulation.executeTick()) {
				// In synchronized mode each iteration waits at the STEP gate.
			}
		} catch (Throwable failure) {
			try {
				finish(false);
			} catch (Throwable cleanupFailure) {
				failure.addSuppressed(cleanupFailure);
			}
			logger.error("FATAL JVM ERROR", failure);
			exitCode = 1;
		} finally {
			closed.countDown();
			try {
				Runtime.getRuntime().removeShutdownHook(shutdown);
			} catch (IllegalStateException shuttingDown) {
				// The hook has already been started by the JVM.
			}
		}
		if (exitCode != 0) System.exit(exitCode);
	}

	public ModelContext<Object> build(ModelContext<Object> context) {
		GlobalVariables.validateNetworkConfiguration();
		if (ownerThread != null) throw new IllegalStateException("Use reset to restart a running simulation");
		start_time = System.currentTimeMillis();
		// Using the models here lets an unknown name in Data.properties stop the run before anything starts.
		logger.info("Driver models: " + Behaviors.carFollowing.name() + " and " + Behaviors.laneChanging.name());
		mainContext = context;
		ownerThread = Thread.currentThread();
		// Opening files and starting workers here lets main unwind a partial
		// startup and keeps clock and API usage free of background services.
		if (GlobalVariables.ENABLE_AGGREGATE_WRITE) agg_logger = new AggregatedLogger();
		background_traffic = new BackgroundTraffic();
		travel_demand = new TravelDemand();
		bus_schedule = new BusSchedule();
		partitioner = new MetisPartition(GlobalVariables.N_Partition);
		if (GlobalVariables.MULTI_THREADING) tscheduler = new ThreadedScheduler(GlobalVariables.N_THREADS);
		if (GlobalVariables.ENABLE_NETWORK) manager = new ConnectionManager();
		if (GlobalVariables.V2X) kafkaManager = new KafkaDataStreamProducer();
		if (GlobalVariables.ENABLE_DATA_COLLECTION) dataCollector = new DataCollector();
		logger.info("Building subcontexts");
		buildSubContexts();
		logger.info("Scheduling events");
		schedule = new TickSchedule();
		initialSnapshot = SnapshotUtil.captureToMemory();
		readyPending = GlobalVariables.SYNCHRONIZED;
		if (manager != null && !readyPending) manager.startServer();
		logger.info("Events scheduled!");
		return context;
	}

	public static void buildSubContexts() {
		// Reserve IDs for the initial fleet before recording the next available ID.
		agentID = 0;
		mets_r.facility.LaneAccessControl.reset();
		// Initialize facilities
		cityContext = new CityContext();
		mainContext.addSubContext(cityContext);

		cityContext.createSubContexts();
		cityContext.buildRoadNetwork();
		mets_r.facility.LaneAccessControl.loadConfiguredFile(getCurrentTick());
		cityContext.setNeighboringGraph();

		bus_schedule.postProcessing();

		// Initialize vehicles
		vehicleContext = new VehicleContext();
		mainContext.addSubContext(vehicleContext);

		createAndStartDataContext();

		// Initialize operational parameters
		cityContext.modifyRoadNetwork(); // This initializes data for path calculation, DO NOT remove it

		initializePartitions();
		if (GlobalVariables.MULTI_THREADING && GlobalVariables.ACTIVE_ROAD_STEPPING) {
			getRoadContext().rebuildActiveRoadsFromState();
		}
	}

	private static void initializePartitions() {
		if (GlobalVariables.MULTI_THREADING) partitioner.first_run();
	}

	// --- Tick execution and clock ---
	// A reset or load changes the logical tick by rebasing the clock on the simulation thread.

	/**
	 * Advance one logical tick. Tick zero establishes the first state before
	 * road movement begins. The free-running final tick is inclusive.
	 */
	public boolean executeTick() {
		if (schedule == null) throw new IllegalStateException("Build the simulation before stepping");
		if (advanceClock()) {
			schedule.execute(getCurrentTick());
			if (GlobalVariables.SYNCHRONIZED) {
				// The first controller must never see a partially initialized tick zero.
				if (readyPending) manager.startServer();
				waitForNextStepCommand();
			}
		}
		if (stopRequested || isStopDue()) {
			finish(true);
			return false;
		}
		return true;
	}

	static boolean advanceClock() {
		synchronized (stepCommandLock) {
			executeBoundaryTasks();
			if (stopRequested || (!bootstrapPending && isStopDue())) return false;
			if (bootstrapPending) bootstrapPending = false;
			else physicalTick++;
			return true;
		}
	}

	public static boolean isStopDue() {
		return !GlobalVariables.SYNCHRONIZED && getCurrentTick() >= GlobalVariables.SIMULATION_STOP_TIME;
	}

	public static int getCurrentTick() {
		return physicalTick - initTick;
	}

	public static int getNextTick() {
		return getCurrentTick() + 1;
	}

	static void rebaseClock(int logicalTick, boolean bootstrap) {
		initTick = physicalTick - logicalTick;
		bootstrapPending = bootstrap;
		if (schedulerAtStepGate) lastStepGateTick = logicalTick;
		setWaitNextStepCommand(GlobalVariables.SYNCHRONIZED ? 0 : -1);
	}

	private static void restartSchedule() {
		schedule = new TickSchedule();
		if (schedulerAtStepGate && bootstrapPending) {
			// A synchronized reset must expose the same fully initialized tick
			// zero as startup, even before the controller sends another STEP.
			schedule.execute(0);
			bootstrapPending = false;
		}
	}

	// --- Scheduled network updates and facility membership ---

	/** Apply queued controls before evaluating lane policies. */
	public void updateLaneAccess() {
		synchronized (stepCommandLock) { executeBoundaryTasks(); }
		LaneAccessControl.updateAtTick(getCurrentTick());
	}

	public static void refreshRoadNetwork() {
		long start = GlobalVariables.ENABLE_SCHEDULER_PROFILING ? System.nanoTime() : 0L;
		cityContext.modifyRoadNetwork();
		if (GlobalVariables.ENABLE_SCHEDULER_PROFILING) {
			roadNetworkRefreshNanos += System.nanoTime() - start;
			roadNetworkRefreshCount++;
		}
	}

	public static void refreshFreeFlowSpeeds() {
		long start = GlobalVariables.ENABLE_SCHEDULER_PROFILING ? System.nanoTime() : 0L;
		cityContext.updateBackgroundSpeeds();
		if (GlobalVariables.ENABLE_SCHEDULER_PROFILING) {
			freeFlowRefreshNanos += System.nanoTime() - start;
			freeFlowRefreshCount++;
		}
	}

	private static void resetScheduledProfiling() {
		roadNetworkRefreshNanos = 0L;
		freeFlowRefreshNanos = 0L;
		roadNetworkRefreshCount = 0L;
		freeFlowRefreshCount = 0L;
	}

	public static void roadTopologyChanged() {
		// RoadContext already refreshes the parallel road partitions.
		if (!GlobalVariables.MULTI_THREADING) schedule.roadTopologyChanged();
	}

	public static void scheduleNewZone(Zone zone) {
		if (GlobalVariables.MULTI_THREADING) partitioner.addZone(zone);
		else schedule.addZone(zone);
	}

	public static void unscheduleZone(Zone zone) {
		if (GlobalVariables.MULTI_THREADING) partitioner.removeZone(zone);
		else schedule.removeZone(zone);
	}

	public static void scheduleNewChargingStation(ChargingStation station) {
		if (GlobalVariables.MULTI_THREADING) partitioner.addChargingStation(station);
		else schedule.addStation(station);
	}

	public static void unscheduleChargingStation(ChargingStation station) {
		if (GlobalVariables.MULTI_THREADING) partitioner.removeChargingStation(station);
		else schedule.removeStation(station);
	}

	// --- Synchronized stepping ---
	// The scheduler can process boundary tasks while it waits for a controller to send STEP.

	/** Wait for STEP without polling. Send a status heartbeat while paused. */
	public void waitForNextStepCommand() {
		synchronized (stepCommandLock) {
			completedTickCount++;
			schedulerAtStepGate = true;
			lastStepGateTick = getCurrentTick();
			lastStepGateEnterMs = System.currentTimeMillis();
			stepCommandLock.notifyAll();
		}
		try {
			long nextHeartbeat = 0;
			Connection lastRecipient = null;
			while (true) {
				Connection recipient;
				int tick;
				boolean sendReady;
				synchronized (stepCommandLock) {
					if (stopRequested) return;
					executeBoundaryTasks();
					tick = getCurrentTick();
					recipient = connection;
					sendReady = readyPending && recipient != null;
					if (sendReady) {
						// A controller may already have queued STEP. Announce the
						// initial state first and retain those credits.
						readyPending = false;
					} else if (waitNextStepCommand != 0 && tick < nextStepTargetTick) {
						waitNextStepCommand = nextStepTargetTick - tick;
						return;
					} else {
						waitNextStepCommand = 0;
						nextStepTargetTick = tick;
						stepGateLoopCount++;
						lastStepGateLoopMs = System.currentTimeMillis();
						if (recipient == null || (recipient == lastRecipient && lastStepGateLoopMs < nextHeartbeat)) {
							stepCommandLock.wait(recipient == null ? 0L : nextHeartbeat - lastStepGateLoopMs);
							continue;
						}
						lastRecipient = recipient;
						nextHeartbeat = lastStepGateLoopMs + 10000L;
					}
				}
				if (sendReady) recipient.sendReadyMessage();
				else recipient.sendStepMessage(tick);
			}
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			if (schedule != null) end();
			logger.warn("STEP gate interrupted at tick {}", getCurrentTick());
		} finally {
			synchronized (stepCommandLock) {
				schedulerAtStepGate = false;
				lastStepGateReleaseMs = System.currentTimeMillis();
				stepCommandLock.notifyAll();
			}
		}
	}

	/** Wake a synchronized run when the controller connects or disconnects. */
	public static void connectionChanged() {
		synchronized (stepCommandLock) {
			stepCommandLock.notifyAll();
		}
	}

	public static StepCommandResult setNextStepCommand(int requestTick, int stepNum) {
		synchronized (stepCommandLock) {
			int currentTick = getCurrentTick();
			if (stopRequested || requestTick != currentTick) {
				return new StepCommandResult(false, currentTick, 0, currentTick);
			}
			int requestedStepNum = Math.max(stepNum, 1);
			// The Python client retries with the remaining steps to its same
			// absolute target, so normal STEP must replace the target.
			nextStepTargetTick = currentTick + requestedStepNum;
			waitNextStepCommand = requestedStepNum;
			lastStepCommandMs = System.currentTimeMillis();
			lastStepCommandRequestTick = requestTick;
			lastStepCommandAcceptedNum = requestedStepNum;
			if (!schedulerAtStepGate && lastStepGateReleaseMs > 0
					&& lastStepCommandMs - lastStepGateReleaseMs > 30000) {
				logger.warn("STEP accepted while scheduler has not returned to the step gate for "
						+ (lastStepCommandMs - lastStepGateReleaseMs) + " ms; status="
						+ getStepStatus());
			}
			stepCommandLock.notifyAll();
			return new StepCommandResult(true, currentTick, requestedStepNum, nextStepTargetTick);
		}
	}

	private static void setWaitNextStepCommand(int stepCommand) {
		synchronized (stepCommandLock) {
			waitNextStepCommand = stepCommand;
			int currentTick = getCurrentTick();
			nextStepTargetTick = stepCommand > 0 ? currentTick + stepCommand : currentTick;
			stepCommandLock.notifyAll();
		}
	}

	public static boolean awaitStepTarget(int targetTick, long timeoutMs) {
		long deadline = System.currentTimeMillis() + Math.max(1L, timeoutMs);
		synchronized (stepCommandLock) {
			while (!(schedulerAtStepGate && lastStepGateTick >= targetTick)) {
				long remaining = deadline - System.currentTimeMillis();
				if (stopRequested || remaining <= 0L) return false;
				try {
					stepCommandLock.wait(remaining);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
			return true;
		}
	}

	public static class StepCommandResult {
		public final boolean accepted;
		public final int currentTick;
		public final int acceptedStepNum;
		public final int targetTick;

		private StepCommandResult(boolean accepted, int currentTick, int acceptedStepNum, int targetTick) {
			this.accepted = accepted;
			this.currentTick = currentTick;
			this.acceptedStepNum = acceptedStepNum;
			this.targetTick = targetTick;
		}
	}

	public static LinkedHashMap<String, Object> getStepStatus() {
		LinkedHashMap<String, Object> status = new LinkedHashMap<String, Object>();
		long now = System.currentTimeMillis();
		synchronized (stepCommandLock) {
			status.put("currentTick", getCurrentTick());
			status.put("completedTickCount", completedTickCount);
			status.put("waitNextStepCommand", waitNextStepCommand);
			status.put("nextStepTargetTick", nextStepTargetTick);
			status.put("schedulerAtStepGate", schedulerAtStepGate);
			status.put("lastStepGateTick", lastStepGateTick);
			status.put("lastStepGateAgeMs", lastStepGateEnterMs == 0 ? -1 : now - lastStepGateEnterMs);
			status.put("lastStepGateReleaseAgeMs", lastStepGateReleaseMs == 0 ? -1 : now - lastStepGateReleaseMs);
			status.put("stepGateLoopCount", stepGateLoopCount);
			status.put("lastStepGateLoopAgeMs", lastStepGateLoopMs == 0 ? -1 : now - lastStepGateLoopMs);
			status.put("lastStepCommandAgeMs", lastStepCommandMs == 0 ? -1 : now - lastStepCommandMs);
			status.put("lastStepCommandRequestTick", lastStepCommandRequestTick);
			status.put("lastStepCommandAcceptedNum", lastStepCommandAcceptedNum);
			status.put("stepGateActionTracked", GlobalVariables.SYNCHRONIZED && schedule != null);
			status.put("scheduledActionCount", 0); // Fixed phases, no queued callbacks.
		}
		if (tscheduler != null) {
			status.put("threadedScheduler", tscheduler.getStatus());
		}
		if (GlobalVariables.ENABLE_SCHEDULER_PROFILING) {
			LinkedHashMap<String, Object> scheduledNanos = new LinkedHashMap<String, Object>();
			scheduledNanos.put("roadNetworkRefresh", roadNetworkRefreshNanos);
			scheduledNanos.put("freeFlowRefresh", freeFlowRefreshNanos);
			status.put("scheduledRefreshCumulativeNanos", scheduledNanos);
			LinkedHashMap<String, Object> scheduledCounts = new LinkedHashMap<String, Object>();
			scheduledCounts.put("roadNetworkRefresh", roadNetworkRefreshCount);
			scheduledCounts.put("freeFlowRefresh", freeFlowRefreshCount);
			status.put("scheduledRefreshCounts", scheduledCounts);
		}
		return status;
	}

	public static LinkedHashMap<String, Object> getCapabilities() {
		LinkedHashMap<String, Object> capabilities = new LinkedHashMap<String, Object>();
		boolean headless = kafkaManager == null && dataCollector == null && agg_logger == null
				&& !GlobalVariables.ENABLE_METRICS_DISPLAY && !GlobalVariables.DEBUG_NETWORK
				&& !logger.isDebugEnabled();
		capabilities.put("headless", headless);
		capabilities.put("networkEnabled", GlobalVariables.ENABLE_NETWORK);
		capabilities.put("synchronized", GlobalVariables.SYNCHRONIZED);
		capabilities.put("v2x", kafkaManager != null);
		capabilities.put("kafkaProducer", kafkaManager != null);
		capabilities.put("dataCollection", dataCollector != null);
		capabilities.put("jsonTrajectoryWrite", dataCollector != null && GlobalVariables.ENABLE_JSON_WRITE);
		capabilities.put("binaryTrajectoryWrite",
				dataCollector != null && GlobalVariables.ENABLE_TRAJECTORY_BINARY_WRITE);
		capabilities.put("aggregateWrite", agg_logger != null);
		capabilities.put("metricsDisplay", GlobalVariables.ENABLE_METRICS_DISPLAY);
		capabilities.put("metricScanning",
				GlobalVariables.ENABLE_METRICS_DISPLAY || GlobalVariables.ENABLE_AGGREGATE_WRITE);
		capabilities.put("schedulerProfiling", GlobalVariables.ENABLE_SCHEDULER_PROFILING);
		capabilities.put("activeRoadStepping", GlobalVariables.ACTIVE_ROAD_STEPPING);
		capabilities.put("taxiPickupLocation", "roadEntry");
		capabilities.put("multiThreading", GlobalVariables.MULTI_THREADING);
		capabilities.put("debugNetwork", GlobalVariables.DEBUG_NETWORK);
		capabilities.put("inboundDebugLogging", logger.isDebugEnabled());
		capabilities.put("runEpoch", runEpoch);
		return capabilities;
	}

	// --- Control commands at tick boundaries ---

	/** Execute a control change with road workers stopped; a successful reply means it is applied. */
	public static <T> T runAtStepBoundary(Callable<T> action) throws Exception {
		return runAtStepBoundary(action, 10000L);
	}

	private static <T> T runAtStepBoundary(Callable<T> action, long timeoutMillis) throws Exception {
		BoundaryTask<T> task;
		synchronized (stepCommandLock) {
			if (stopRequested) throw new IllegalStateException("Simulation has ended");
			if (schedulerAtStepGate && waitNextStepCommand == 0) return action.call();
			long requestedEpoch = runEpoch;
			task = new BoundaryTask<T>(() -> {
				if (requestedEpoch != runEpoch) throw new IllegalStateException("Simulation changed before command execution");
				return action.call();
			});
			boundaryTasks.add(task);
			stepCommandLock.notifyAll();
		}
		try {
			return task.get(timeoutMillis, TimeUnit.MILLISECONDS);
		} catch (TimeoutException | InterruptedException unavailable) {
			if (task.cancelBeforeStart()) {
				boundaryTasks.remove(task);
				if (unavailable instanceof InterruptedException) Thread.currentThread().interrupt();
				throw new IllegalStateException("No safe simulation boundary reached; command cancelled before execution", unavailable);
			}
			// Once a bounded mutation has started, await its actual result instead
			// of reporting cancellation while it continues changing the network.
			boolean interrupted = unavailable instanceof InterruptedException;
			try {
				while (true) {
					try { return task.get(); }
					catch (InterruptedException again) { interrupted = true; }
					catch (ExecutionException failure) { throw boundaryFailure(failure); }
				}
			} finally { if (interrupted) Thread.currentThread().interrupt(); }
		} catch (ExecutionException failure) { throw boundaryFailure(failure); }
	}

	private static Exception boundaryFailure(ExecutionException failure) {
		Throwable cause = failure.getCause();
		return cause instanceof Exception ? (Exception) cause : new IllegalStateException(cause);
	}

	/** Called only from quiescent scheduler positions, under the step-command lock. */
	private static void executeBoundaryTasks() {
		BoundaryTask<?> task;
		while ((task = boundaryTasks.poll()) != null) task.run();
	}

	private static final class BoundaryTask<T> extends FutureTask<T> {
		private final AtomicBoolean claimed = new AtomicBoolean();
		BoundaryTask(Callable<T> action) { super(action); }
		@Override public void run() { if (claimed.compareAndSet(false, true)) super.run(); }
		boolean cancelBeforeStart() {
			if (!claimed.compareAndSet(false, true)) return false;
			return super.cancel(false);
		}
	}

	public static long getRunEpoch() {
		return runEpoch;
	}

	private static void beginNewRunEpoch() {
		runEpoch++;
		SimulationEventJournal.reset(runEpoch);
		controlHandler.resetRunEpoch(runEpoch);
	}

	// --- Lifecycle commands and reset ---

	/** Execute reset, save and load only after the previous tick has completed. */
	private static <T> T lifecycleCommand(Callable<T> command) {
		try {
			if (ownerThread == null || Thread.currentThread() == ownerThread) return command.call();
			return runAtStepBoundary(command, 30000L);
		} catch (Exception failure) {
			throw new IllegalStateException("Failed to apply lifecycle command", failure);
		}
	}

	public static void deferredReset() {
		lifecycleCommand(() -> {
			reset();
			return null;
		});
	}

	public static boolean deferredLoad(String zipPath) {
		return deferredLoad(zipPath, false);
	}

	public static boolean deferredLoad(String zipPath, boolean reloadNetwork) {
		return lifecycleCommand(() -> load(zipPath, reloadNetwork));
	}

	/** Restore the startup snapshot when the current facilities still match it. Otherwise rebuild the simulation. */
	public static void reset() {
		if (initialSnapshot == null) {
			logger.warn("Fast reset baseline is unavailable; falling back to full rebuild reset.");
			resetByRebuild();
			return;
		}
		if (!SnapshotUtil.matchesCurrentFacilityMembership(initialSnapshot)) {
			logger.warn("Facility membership changed since startup; falling back to full rebuild reset.");
			resetByRebuild();
			return;
		}

		logger.info("Restart the simulation from the in-memory tick-0 baseline!");
		beginNewRunEpoch();
		stopAndRemoveDataContext();
		if (vehicleContext != null) {
			mainContext.removeSubContext(vehicleContext);
		}
		closeAggregateLogger(false);
		travel_demand.close();

		coSimRoads.clear();
		rebaseClock(0, true);

		GlobalVariables.RandomGenerator = new Random(GlobalVariables.RANDOM_SEED);
		BusSchedule.route_num = 0;

		recreateAggregateLogger();
		background_traffic = new BackgroundTraffic();
		travel_demand = new TravelDemand();
		bus_schedule = new BusSchedule();
		for (Zone z : getZoneContext().getAll()) {
			z.traversingBusRoutes.clear();
		}
		bus_schedule.postProcessing();

		partitioner = new MetisPartition(GlobalVariables.N_Partition);
		if (tscheduler != null) {
			tscheduler.resetTickGuards();
		}
		resetScheduledProfiling();

		vehicleContext = new VehicleContext(true);
		mainContext.addSubContext(vehicleContext);
		createAndStartDataContext();

		SnapshotUtil.restoreToCurrentContexts(initialSnapshot);

		initializePartitions();

		restartSchedule();
		logger.info("FAST RESET OK: restored tick-0 state without rebuilding facilities"
				+ " (initTick=" + initTick + ")");
	}

	private static void resetByRebuild() {
		logger.info("Restart the simulation!");
		beginNewRunEpoch();

		stopAndRemoveDataContext();
		closeAggregateLogger(false);
		travel_demand.close();

		mainContext.removeSubContext(cityContext);
		mainContext.removeSubContext(vehicleContext);

		// Release stale Road references so query_coSimVehicle cannot return
		// vehicle IDs from the previous run before set_cosim_road is called again.
		coSimRoads.clear();

		// CRITICAL: drop the SumoXML singleton so the next getData() call re-parses
		// the network file. Without this, RoadContext/LaneContext/CityContext would
		// reuse the SAME Road/Lane/Junction/Signal objects from the previous run,
		// carrying over nVehicles_, firstVehicle_/lastVehicle_ macro-list pointers,
		// departureVehMap, toAddDepartureVeh, travelTime, currentFlow, etc. That is
		// what produced the cross-run vehicleOnRoad inflation (e.g. 766 -> 1418 ->
		// 1788 -> 2102 at tick=0 over successive resets even with zero fleet).
		SumoXML.data = null;

		// Construct roads, signals and plans at the same logical time as build().
		rebaseClock(PRE_START_TICK, false);

		GlobalVariables.RandomGenerator = new Random(GlobalVariables.RANDOM_SEED);
		BSMDataStream.setRandom(BSMDataStream.newNoiseRandom());
		BusSchedule.route_num = 0;

		recreateAggregateLogger();
		background_traffic = new BackgroundTraffic();
		travel_demand = new TravelDemand();
		bus_schedule = new BusSchedule();
		partitioner = new MetisPartition(GlobalVariables.N_Partition);
		if (tscheduler != null) {
			tscheduler.resetTickGuards();
		}
		resetScheduledProfiling();

		// Only expose tick zero after the pre-start state is ready.
		buildSubContexts();
		rebaseClock(0, true);

		// Post-reset integrity check: verify the new road network is truly fresh.
		// If any road still reports a non-zero vehicle count immediately after
		// rebuilding, it means we are still pointing at stale Road objects from a
		// previous run (or removeSubContext did not actually drop the old subgraph).
		// This is the diagnostic the inter-run vehOnRoad inflation needs.
		int leakedRoads = 0;
		int leakedTotal = 0;
		int firstLeakedID = -1;
		int firstLeakedCount = 0;
		for (Road r : getRoadContext().getAll()) {
			int n = r.getVehicleNum();
			if (n != 0) {
				leakedRoads++;
				leakedTotal += n;
				if (firstLeakedID < 0) {
					firstLeakedID = r.getID();
					firstLeakedCount = n;
				}
			}
		}
		int privEV = getVehicleContext().getPrivateEVs().size();
		int privGV = getVehicleContext().getPrivateGVs().size();
		int taxis = getVehicleContext().getTaxis().size();
		int buses = getVehicleContext().getBuses().size();
		int roadCount = getRoadContext().getAll().size();
		if (leakedRoads > 0) {
			logger.warn("POST-RESET LEAK: " + leakedRoads + " road(s) still have nVehicles_>0; "
					+ "first road=" + firstLeakedID + " count=" + firstLeakedCount
					+ " total=" + leakedTotal + " over " + roadCount + " roads");
		} else {
			logger.info("POST-RESET OK: all " + roadCount + " roads have nVehicles_=0");
		}
		logger.info("POST-RESET fleet: privateEV=" + privEV + " privateGV=" + privGV
				+ " taxis=" + taxis + " buses=" + buses + " (initTick=" + initTick + ")");

		restartSchedule();
	}

	// --- Save and load ---

	public static boolean save(String zipPath) {
		return lifecycleCommand(() -> {
			try {
				SnapshotUtil.saveToZip(zipPath);
				return true;
			} catch (Exception failure) {
				logger.error("Failed to save simulation state", failure);
				return false;
			}
		});
	}

	public static boolean load(String zipPath) {
		return load(zipPath, false);
	}

	public static boolean load(String zipPath, boolean reloadNetwork) {
		try {
			SnapshotUtil.loadFromZip(zipPath, reloadNetwork);
			return true;
		} catch (Exception e) {
			logger.error("Failed to load simulation state: " + e.getMessage());
			e.printStackTrace();
			return false;
		}
	}

	public static void restoreForLoadWithoutNetworkRebuild(SnapshotUtil.SimulationSnapshot snapshot, int savedTick) {
		logger.info("Fast-loading simulation state without rebuilding network facilities...");
		beginNewRunEpoch();
		stopAndRemoveDataContext();
		if (vehicleContext != null) {
			mainContext.removeSubContext(vehicleContext);
		}
		closeAggregateLogger(false);
		if (travel_demand != null) {
			travel_demand.close();
		}

		coSimRoads.clear();

		rebaseClock(0, false);

		recreateAggregateLogger();
		background_traffic = new BackgroundTraffic();
		travel_demand = new TravelDemand();
		BusSchedule.route_num = 0;
		bus_schedule = new BusSchedule();
		for (Zone z : getZoneContext().getAll()) {
			z.traversingBusRoutes.clear();
		}
		bus_schedule.postProcessing();

		partitioner = new MetisPartition(GlobalVariables.N_Partition);
		if (tscheduler != null) {
			tscheduler.resetTickGuards();
		}
		resetScheduledProfiling();

		vehicleContext = new VehicleContext(true);
		mainContext.addSubContext(vehicleContext);
		createAndStartDataContext();

		// Entry deadlines, route permission checks, and restored queues must see
		// the saved logical time, not the temporary zero used during construction.
		rebaseClock(savedTick, false);
		SnapshotUtil.restoreToCurrentContexts(snapshot);

		initializePartitions();

		schedule = new TickSchedule();
		schedule.restoreDemand(savedTick);
		logger.info("FAST LOAD OK: restored saved tick " + savedTick
				+ " without rebuilding facilities (initTick=" + initTick + ")");
	}

	/**
	 * Rebuild the simulation infrastructure for load.
	 * Similar to reset() but creates a VehicleContext without auto-generating vehicles,
	 * since those will be restored from the snapshot.
	 */
	public static void rebuildForLoad(int savedInitTick, int savedTick) {
		logger.info("Rebuilding simulation infrastructure for load...");
		beginNewRunEpoch();

		stopAndRemoveDataContext();
		closeAggregateLogger(false);
		travel_demand.close();

		mainContext.removeSubContext(cityContext);
		mainContext.removeSubContext(vehicleContext);

		// Release stale Road references so query_coSimVehicle cannot return
		// vehicle IDs from the previous run before set_cosim_road is called again.
		coSimRoads.clear();

		// Drop the SumoXML singleton (see reset() for rationale): forces a fresh
		// parse so RoadContext/LaneContext/CityContext do NOT reuse facility
		// objects (Road/Lane/Junction/Signal) carrying state from the prior run.
		SumoXML.data = null;

		rebaseClock(0, false);

		// Reinitialize data structures
		recreateAggregateLogger();
		background_traffic = new BackgroundTraffic();
		travel_demand = new TravelDemand();
		BusSchedule.route_num = 0;
		bus_schedule = new BusSchedule();
		partitioner = new MetisPartition(GlobalVariables.N_Partition);
		if (tscheduler != null) {
			tscheduler.resetTickGuards();
		}
		resetScheduledProfiling();

		// Rebuild city context (roads, zones, charging stations from data.properties)
		cityContext = new CityContext();
		mainContext.addSubContext(cityContext);
		cityContext.createSubContexts();
		cityContext.buildRoadNetwork();
		cityContext.setNeighboringGraph();
		bus_schedule.postProcessing();

		// Create empty vehicle context (vehicles will be restored from snapshot)
		vehicleContext = new VehicleContext(true);
		mainContext.addSubContext(vehicleContext);

		// Rebuild data context only when trajectory collection is enabled.
		createAndStartDataContext();

		// Initialize operational parameters
		cityContext.modifyRoadNetwork();

		initializePartitions();

		rebaseClock(savedTick, false);
		schedule = new TickSchedule();
		schedule.restoreDemand(savedTick);
		logger.info("Infrastructure rebuilt. Tick offset set to match saved tick: " + savedTick);
	}

	// --- Data collection, logging and shutdown ---

	private static void createAndStartDataContext() {
		dataContext = null;
		if (!GlobalVariables.ENABLE_DATA_COLLECTION) {
			return;
		}
		dataContext = new DataCollectionContext();
		mainContext.addSubContext(dataContext);
		dataContext.startCollecting();
	}

	private static void stopAndRemoveDataContext() {
		if (dataContext == null) {
			return;
		}
		dataContext.stopCollecting();
		mainContext.removeSubContext(dataContext);
		dataContext = null;
	}

	private static void closeAggregateLogger(boolean recordUnfinishedTrips) {
		if (agg_logger == null) {
			return;
		}
		if (recordUnfinishedTrips) {
			agg_logger.recordUnfinishedTrips();
		}
		agg_logger.close();
		agg_logger = null;
	}

	private static void recreateAggregateLogger() {
		closeAggregateLogger(false);
		agg_logger = GlobalVariables.ENABLE_AGGREGATE_WRITE ? new AggregatedLogger() : null;
	}

	/** Wake the owner thread. Only that thread drains writers and stops the server. */
	public static void end() {
		synchronized (stepCommandLock) {
			stopRequested = true;
			stepCommandLock.notifyAll();
		}
	}

	private static synchronized void finish(boolean successful) {
		if (finished) return;
		finished = true;
		end();
		BoundaryTask<?> task;
		while ((task = boundaryTasks.poll()) != null) task.cancelBeforeStart();
		logger.info("Finished sim: " + (System.currentTimeMillis() - start_time));
		try {
			// Close all independent resources even on a writer failure. An end
			// acknowledgement permits the controller to remove the container.
			RuntimeException failure = null;
			for (Runnable close : new Runnable[] {
					() -> { if (tscheduler != null) tscheduler.shutdownScheduler(); },
					() -> closeAggregateLogger(successful),
					() -> { if (dataContext != null) dataContext.stopCollecting(); },
					() -> { if (kafkaManager != null) kafkaManager.close(); },
					() -> { if (travel_demand != null) travel_demand.close(); }
			}) {
				try { close.run(); }
				catch (RuntimeException error) {
					if (failure == null) failure = error;
					else failure.addSuppressed(error);
				}
			}
			if (failure != null) throw failure;
			Connection completed = connection;
			if (successful && completed != null) completed.sendStopMessage();
		} finally {
			if (manager != null) manager.stopServer();
		}
	}

	// --- Agent IDs and context access ---

	public static int generateAgentID() {
		return ContextCreator.agentID++;
	}

	public static VehicleContext getVehicleContext() {
		return (VehicleContext) mainContext.findContext("VehicleContext");
	}

	public static CityContext getCityContext() {
		return (CityContext) mainContext.findContext("CityContext");
	}

	public static ZoneContext getZoneContext() {
		return (ZoneContext) mainContext.findContext("ZoneContext");
	}

	public static ChargingStationContext getChargingStationContext() {
		return (ChargingStationContext) mainContext.findContext("ChargingStationContext");
	}

	public static RoadContext getRoadContext() {
		return (RoadContext) mainContext.findContext("RoadContext");
	}

	public static LaneContext getLaneContext() {
		return (LaneContext) mainContext.findContext("LaneContext");
	}

	public static JunctionContext getJunctionContext() {
		return (JunctionContext) mainContext.findContext("JunctionContext");
	}

	public static NodeContext getNodeContext() {
		return (NodeContext) mainContext.findContext("NodeContext");
	}

	public static SignalContext getSignalContext() {
		return (SignalContext) mainContext.findContext("SignalContext");
	}

	public static SimWeightedGraph<Node, RoadEdge<Node>> getRoadNetwork() {
		return getCityContext().getRoadNetwork();
	}

	public static Geography<Zone> getZoneGeography() {
		return getZoneContext().getGeography();
	}

	public static Geography<ChargingStation> getChargingStationGeography() {
		return getChargingStationContext().getGeography();
	}

	public static Geography<Road> getRoadGeography() {
		return getRoadContext().getGeography();
	}

	public static Geography<Lane> getLaneGeography() {
		return getLaneContext().getGeography();
	}

	public static Geography<Junction> getJunctionGeography() {
		return getJunctionContext().getGeography();
	}
}
