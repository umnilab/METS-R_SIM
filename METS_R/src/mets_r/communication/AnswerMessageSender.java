package mets_r.communication;

import java.io.IOException;
import java.util.HashMap;
import org.eclipse.jetty.websocket.api.Session;
import org.json.simple.JSONObject;

/** Sends the ready and end notifications for a simulation run. */
public class AnswerMessageSender extends MessageSender{
	public void sendReadyMessage(Session session) throws IOException{
		HashMap<String, Object> jsonObj = new HashMap<String, Object>();
		jsonObj.put("messageType", "ready");
		jsonObj.put("status", "ok");
		String message = JSONObject.toJSONString(jsonObj);
		super.sendMessage(session, message);
	}
	
	public void sendStopMessage(Session session) throws IOException{
		HashMap<String, Object> jsonObj = new HashMap<String, Object>();
		jsonObj.put("messageType", "end");
		jsonObj.put("status", "ok");
		String message = JSONObject.toJSONString(jsonObj);
		super.sendMessage(session, message);
	}
}
