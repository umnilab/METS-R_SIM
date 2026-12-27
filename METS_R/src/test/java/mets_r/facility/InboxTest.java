package mets_r.facility;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.ToIntFunction;

import org.junit.jupiter.api.Test;

class InboxTest {
	@Test
	void emptyAndSingleItemDrainsNeedNoIdLookup() {
		var queue = new ConcurrentLinkedQueue<String>();
		ToIntFunction<String> unused = item -> fail("No comparison needed");
		assertEquals(List.of(), Inbox.drain(queue, unused));
		queue.add("only");
		assertEquals(List.of("only"), Inbox.drain(queue, unused));
		assertTrue(queue.isEmpty());
	}

	@Test
	void ordersSparseSignedIdsAndPreservesArrivalOrderForTies() {
		record Item(int id, String name) {}
		var first = new Item(42, "first");
		var second = new Item(42, "second");
		var high = new Item(Integer.MAX_VALUE, "high");
		var low = new Item(Integer.MIN_VALUE, "low");
		var queue = new ConcurrentLinkedQueue<>(List.of(first, high, second, low));
		assertEquals(List.of(low, first, second, high), Inbox.drain(queue, Item::id));
		assertTrue(queue.isEmpty());
		queue.addAll(List.of(high, low));
		assertEquals(List.of(low, high), Inbox.drain(queue, Item::id));
	}
}
