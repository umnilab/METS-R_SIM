package mets_r.communication;

/** Reads buffered snapshots and reports the earliest tick still needed. Adapted from A-RESCUE. */
public interface DataConsumer {

	/**
	 * Starts the consumer processing data from the buffer. If this is the first
	 * time the consumer has started or the first start of the consumer after a
	 * reset, it will begin from the first item in the buffer at that time. If the
	 * consumer is paused, it should continue operation with a call to this method
	 * from the point in the buffer where it was paused.
	 * 
	 * @throws Throwable if the consumer cannot be started.
	 */
	public void startConsumer() throws Throwable;

	/**
	 * Returns the current tick the data consumer is processing.
	 * 
	 * The value returned should be a guarantee the consumer has finished processing
	 * any buffer data with an earlier simulation tick so that the data collection
	 * system knows it is safe to delete this data from the viewpoint of this data
	 * consumer. A consumer that has not yet been started is expected to return zero
	 * or a negative value. A paused consumer should report the position at which is
	 * paused until it has been stopped as the buffer will need to know how much
	 * data to retain if it is to be restarted.
	 * 
	 * @return the current tick the data consumer is processing.
	 */
	public int getTick();

}
