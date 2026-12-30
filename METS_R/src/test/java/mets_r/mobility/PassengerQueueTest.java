package mets_r.mobility;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

@Isolated
class PassengerQueueTest {
	private static Request request(int limit) {
		Request request = new Request(1, 2, 10, 20, 1);
		request.setMaxWaitingTime(limit);
		return request;
	}

	@Test
	void skipsRequestsBetweenDeadlinesAndRebuildsTheBoundAfterDispatch() {
		class Probe extends Request {
			int reads;
			Probe() {
				super(1, 2, 10, 20, 1);
				setMaxWaitingTime(80);
			}
			@Override long deadline() {
				reads++;
				return super.deadline();
			}
		}
		PassengerQueue queue = new PassengerQueue();
		Request early = request(50);
		Probe probe = new Probe();
		queue.add(early);
		queue.add(probe);
		probe.reads = 0;
		for (int i = 0; i < 4; i++) queue.advance(10, r -> fail());
		assertEquals(0, probe.reads);
		assertSame(early, queue.poll());
		queue.advance(10, r -> fail()); // stale bound after dispatch
		probe.reads = 0;
		for (int i = 0; i < 2; i++) queue.advance(10, r -> fail());
		assertEquals(0, probe.reads);
		assertEquals(70, probe.getCurrentWaitingTime());
		assertEquals(40, early.getCurrentWaitingTime());
		List<Request> expired = new ArrayList<>();
		queue.advance(10, expired::add);
		assertEquals(List.of(probe), expired);
	}

	@Test
	void freezesWaitForIndividualAndBulkRemovalsAndResumesOnAnotherClock() {
		PassengerQueue queue = new PassengerQueue();
		Request first = request(100), middle = request(35), last = request(100);
		queue.addAll(List.of(first, middle, last));
		queue.advance(10, r -> fail());
		var it = queue.iterator();
		it.next();
		assertSame(middle, it.next());
		it.remove();
		queue.advance(10, r -> fail());
		queue.removeAll(List.of(first));
		queue.advance(10, r -> fail());
		queue.clear();
		queue.add(request(500));
		queue.advance(100, r -> fail());
		assertEquals(10, middle.getCurrentWaitingTime());
		assertEquals(20, first.getCurrentWaitingTime());
		assertEquals(30, last.getCurrentWaitingTime());

		middle.waitNextTime(13); // elapsed while matched, before rematch
		PassengerQueue other = new PassengerQueue();
		other.add(request(500));
		other.advance(70, r -> fail());
		other.add(middle);
		other.advance(10, r -> fail());
		List<Request> expired = new ArrayList<>();
		other.advance(10, expired::add);
		other.advance(10, r -> fail());
		assertEquals(List.of(middle), expired);
		assertEquals(43, middle.getCurrentWaitingTime());
	}

	@Test
	void usesLongClockAndExpiresOnTheFirstRefreshAcrossTheIntegerLimit() {
		PassengerQueue queue = new PassengerQueue();
		Request request = request(Integer.MAX_VALUE);
		queue.add(request);
		queue.advance(Integer.MAX_VALUE - 3, r -> fail());
		List<Request> expired = new ArrayList<>();
		queue.advance(10, expired::add);
		assertEquals(List.of(request), expired);
		assertEquals(Integer.MAX_VALUE, request.getCurrentWaitingTime());
		Request next = request(5);
		queue.add(next);
		queue.advance(5, expired::add);
		assertEquals(List.of(request, next), expired);
		assertTrue(queue.isEmpty());
	}

	@Test
	void matchesEagerAgingUnderMixedOperations() {
		Random random = new Random(42);
		PassengerQueue queue = new PassengerQueue();
		// Reference FIFO stores its own absolute waits and never caches a deadline.
		LinkedHashMap<Request, Integer> waits = new LinkedHashMap<>();
		for (int i = 0; i < 10000; i++) {
			int op = random.nextInt(12);
			if (waits.isEmpty() || op < 4) {
				Request request = request(1 + random.nextInt(300));
				int initial = random.nextInt(40);
				request.setCurrentWaitingTime(initial);
				waits.put(request, initial);
				queue.add(request);
			} else if (op < 9) {
				Request request = new ArrayList<>(waits.keySet()).get(random.nextInt(waits.size()));
				switch (op) {
				case 4 -> {
					assertTrue(queue.remove(request));
					assertEquals(waits.remove(request), request.getCurrentWaitingTime());
				}
				case 5 -> {
					int extra = random.nextInt(80);
					request.waitNextTime(extra);
					waits.put(request, waits.get(request) + extra);
				}
				case 6 -> {
					int adjusted = random.nextInt(100);
					request.setCurrentWaitingTime(adjusted);
					waits.put(request, adjusted);
				}
				case 7 -> request.setMaxWaitingTime(1 + random.nextInt(200));
				case 8 -> request.setGeneratedMaxWaitingTime(1 + random.nextInt(200));
				}
			} else {
				int step = 1 + random.nextInt(20);
				waits.replaceAll((r, wait) -> wait + step);
				List<Request> expected = waits.keySet().stream()
						.filter(r -> waits.get(r) >= r.getMaxWaitingTime()).toList();
				List<Request> actual = new ArrayList<>();
				queue.advance(step, actual::add);
				assertEquals(expected, actual);
				actual.forEach(r -> assertEquals(waits.remove(r), r.getCurrentWaitingTime()));
			}
			assertIterableEquals(waits.keySet(), queue);
			waits.forEach((r, wait) -> assertEquals(wait, r.getCurrentWaitingTime()));
		}
	}
}
