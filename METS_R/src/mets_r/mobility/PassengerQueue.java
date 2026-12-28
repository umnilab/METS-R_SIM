package mets_r.mobility;

import java.util.AbstractQueue;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.function.Consumer;

/**
 * FIFO for active passengers in one zone. Only zone refreshes advance the clock.
 * Removing a request freezes its wait, including removals through control APIs.
 */
public final class PassengerQueue extends AbstractQueue<Request> {
	private final LinkedList<Request> requests = new LinkedList<>();
	private long elapsedTicks;
	private long nextCheck = Long.MAX_VALUE;

	long elapsedTicks() {
		return elapsedTicks;
	}

	// Dispatch or a longer limit can leave this bound early. Recompute it on
	// the next due refresh so removal never needs to search for a new minimum.
	void noteDeadline(Request request) {
		nextCheck = Math.min(nextCheck, request.deadline());
	}

	@Override
	public boolean offer(Request request) {
		request.startWaiting(this);
		requests.addLast(request);
		noteDeadline(request);
		return true;
	}

	@Override
	public int size() {
		return requests.size();
	}

	@Override
	public Request peek() {
		return requests.peekFirst();
	}

	@Override
	public Request poll() {
		Request request = requests.pollFirst();
		if (request != null) removed(request);
		return request;
	}

	private void removed(Request request) {
		request.stopWaiting();
		if (requests.isEmpty()) nextCheck = Long.MAX_VALUE;
	}

	@Override
	public Iterator<Request> iterator() {
		Iterator<Request> it = requests.iterator();
		return new Iterator<>() {
			private Request current;

			@Override
			public boolean hasNext() {
				return it.hasNext();
			}

			@Override
			public Request next() {
				current = it.next();
				return current;
			}

			@Override
			public void remove() {
				it.remove();
				removed(current);
			}
		};
	}

	/** Advance all waits in constant time unless a deadline may have been reached. */
	public void advance(int ticks, Consumer<Request> onLeave) {
		if (requests.isEmpty()) return;
		elapsedTicks += ticks;
		if (elapsedTicks < nextCheck) return;

		long earliest = Long.MAX_VALUE;
		for (Iterator<Request> it = requests.iterator(); it.hasNext();) {
			Request request = it.next();
			long deadline = request.deadline();
			if (deadline <= elapsedTicks) {
				it.remove();
				request.stopWaiting();
				onLeave.accept(request);
			} else {
				earliest = Math.min(earliest, deadline);
			}
		}
		nextCheck = earliest;
	}
}
