package mets_r.communication;

import java.util.HashMap;
import java.util.Map;

import org.json.simple.JSONObject;

/** Maps controller message types to handlers that build response records. */
public abstract class MessageHandler {
	// Map to associate message types with their corresponding handler methods
    protected final Map<String, CustomizableHandler> messageHandlers = new HashMap<>();;
	protected int count; // Number of received messages
	
	@FunctionalInterface
    interface CustomizableHandler {
		HashMap<String, Object> handle(JSONObject jsonMsg);
	}
	
	/** Return whether this handler exposes the supplied operation name. */
	public boolean supports(String msgType) {
		return msgType != null && this.messageHandlers.containsKey(msgType);
	}
	
}
