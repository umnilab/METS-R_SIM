package mets_r.communication;


/**
 * Inherent from A-RESCUE
 * 
 * Classes wishing to read data from the METS_R data collection buffer should
 * implement the methods of this interface and be registered with the
 * DataCollector instance within the program.
 * 
 * Data consumers are required to respond to simple control signals (start,
 * stop, reset, etc.) as well as provide the current tick number of the
 * simulation they are processing from the buffer. The data collection buffer
 * will attempt to manage the buffer and purge any unnecessary data. Once all
 * registered consumers have signaled they are past a particular tick in the
 * buffer (which is stored sequentially), the data collector is free to discard
 * that data item to free memory within the simulation.
 * 
 * @author Christopher Thompson
 **/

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
