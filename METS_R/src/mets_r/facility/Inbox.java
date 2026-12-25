package mets_r.facility;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.function.ToIntFunction;

/** Workers add in any order. Draining sorts by ID so the result does not depend on thread timing. */
final class Inbox {
	private Inbox() {
	}

	static <T> List<T> drain(Queue<T> queue, ToIntFunction<? super T> id) {
		List<T> items = new ArrayList<T>();
		for (T item = queue.poll(); item != null; item = queue.poll()) items.add(item);
		items.sort((a, b) -> Integer.compare(id.applyAsInt(a), id.applyAsInt(b)));
		return items;
	}
}
