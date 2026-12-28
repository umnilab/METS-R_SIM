package mets_r.facility;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Queue;
import java.util.function.ToIntFunction;

/** Workers add in any order. Draining sorts by ID so the result does not depend on thread timing. */
final class Inbox {
	private Inbox() {
	}

	/** Iterate the returned batch without modifying it. Empty and single-item batches are immutable. */
	static <T> List<T> drain(Queue<T> queue, ToIntFunction<? super T> id) {
		T first = queue.poll();
		if (first == null) return List.of();
		T second = queue.poll();
		if (second == null) return List.of(first);

		List<T> items = new ArrayList<>();
		items.add(first);
		for (T item = second; item != null; item = queue.poll()) items.add(item);
		items.sort(Comparator.comparingInt(id));
		return items;
	}
}
