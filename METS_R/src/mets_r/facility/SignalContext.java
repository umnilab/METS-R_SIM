package mets_r.facility;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;

import mets_r.ContextCreator;

/** Indexes signals by group and schedules transitions at their next phase deadlines. */
public class SignalContext extends FacilityContext<Signal> {
	// --- Constants ---

	public static final boolean USE_CALENDAR =
			Boolean.parseBoolean(System.getProperty("metsr.signalCalendar", "true"));

	// --- Private fields ---

	private final TreeMap<Integer, List<Signal>> deadlines = new TreeMap<>();
	private final AtomicBoolean calendarDirty = new AtomicBoolean(true);

	private Map<String, List<Integer>> signalGroup;

	// --- Signal registration ---

	public SignalContext() {
		super("SignalContext");
		signalGroup = new LinkedHashMap<String, List<Integer>>();
		ContextCreator.logger.info("SignalContext creation");
	}

	@Override
	public synchronized void put(int id, Signal signal) {
		Signal previous = get(id);
		if (previous != null) previous.trackDeadlines(null);
		super.put(id, signal);
		signal.trackDeadlines(calendarDirty);
		calendarDirty.set(true);
	}

	@Override
	public synchronized void remove(int id) {
		Signal previous = get(id);
		if (previous == null) return;
		previous.trackDeadlines(null);
		super.remove(id);
		calendarDirty.set(true);
	}

	// --- Transition calendar ---

	/**
	 * Called by the simulation thread at the original signal refresh interval.
	 * Keep exact deadlines so offsets and short or zero phases retain their
	 * original catch-up behavior. No worker barrier is needed for independent
	 * signal changes completed before the next movement phase.
	 */
	public synchronized void stepDueSignals() {
		int tick = ContextCreator.getCurrentTick();
		// Clear before reading any deadlines. A concurrent timing command then
		// either appears in this index or marks it for the next refresh. Setters
		// never take the calendar monitor while holding a signal monitor.
		if (calendarDirty.getAndSet(false)) {
			deadlines.clear();
			for (Signal signal : getAll()) schedule(signal);
		}
		while (!deadlines.isEmpty() && deadlines.firstKey() <= tick) {
			List<Signal> due = deadlines.pollFirstEntry().getValue();
			for (Signal signal : due) {
				signal.step();
				schedule(signal);
			}
		}
	}

	private void schedule(Signal signal) {
		deadlines.computeIfAbsent(signal.getNextUpdateTick(), ignored -> new ArrayList<>()).add(signal);
	}

	// --- Signal groups ---

	public void registerSignal(String origID, Signal signal) {
		if(!signalGroup.containsKey(origID)) {
			ArrayList<Integer> oneGroup = new ArrayList<Integer>();
			signalGroup.put(origID, oneGroup);
		}
		signalGroup.get(origID).add(signal.getID());
	}

	public List<Integer> getOneGroup(String origID) {
		if(signalGroup.containsKey(origID)) {
			return signalGroup.get(origID);
		}
		else {
			return null;
		}
	}

	public List<String> getAllGroupIDs(){
		List<String> res = new ArrayList<String>();
		for(String groupID: signalGroup.keySet()) {
			res.add(groupID);
		}
		return res;
	}
}
