package mets_r.mobility;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

class TransferBatchTest {
	private record Transfer(int priority, int id, int arrival) {}

	@Test
	void matchesStablePriorityThenIdOrderAndReadsEveryPriorityOnceBeforeAnyMove() {
		var queue = new ArrayDeque<Transfer>();
		var rng = new Random(42);
		for (int i = 0; i < 1500; i++) queue.add(new Transfer(rng.nextInt(4), rng.nextInt(100), i));
		var expected = queue.stream().sorted(Comparator.comparingInt(Transfer::priority)
				.thenComparingInt(Transfer::id)).toList();
		var unranked = new HashSet<>(queue);
		var batch = new VehicleContext.TransferBatch<Transfer>(t -> {
			assertTrue(unranked.remove(t), () -> "priority read twice for " + t);
			return t.priority();
		}, Comparator.comparingInt(Transfer::id));
		var moved = new ArrayList<Transfer>();
		batch.process(queue, transfer -> {
			if (moved.isEmpty()) assertTrue(unranked.isEmpty(), "transfer before all priorities were read");
			moved.add(transfer);
		});
		assertEquals(expected, moved);
		assertTrue(queue.isEmpty());
	}

	@Test
	void defersNewTransfersAndClearsAllRanksEvenOnFailure() {
		var queue = new ArrayDeque<>(List.of(3, 0, 2));
		var batch = new VehicleContext.TransferBatch<Integer>(i -> i, Integer::compare);
		assertThrows(IllegalStateException.class, () -> batch.process(queue, i -> {
			queue.add(1);
			throw new IllegalStateException();
		}));
		var moved = new ArrayList<Integer>();
		batch.process(queue, moved::add);
		assertEquals(List.of(1), moved);
		batch.process(queue, i -> fail("repeated transfer " + i));
	}
}
