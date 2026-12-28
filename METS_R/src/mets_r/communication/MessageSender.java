package mets_r.communication;

import java.io.IOException;

import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.api.Callback;
import java.util.concurrent.CompletionException;

/** Serializes WebSocket writes by session so replies and tick notifications can share a connection. */
public abstract class MessageSender {
	protected int count; // Number of completed writes
	
	public void sendMessage(Session session, String message) throws IOException {
		if (message == null || message.trim().length() < 1) {
			return;
		}

		if (session == null) {
			throw new IOException("Socket session is not open.");
		}
		synchronized (session) {
			// Serialize writes to allow only one pending write per
			// session, while METS-R can send replies and step notifications from
			// different threads.
			if (!session.isOpen()) {
				throw new IOException("Socket session is not open.");
			}
			try {
				Callback.Completable.with(callback -> session.sendText(message, callback)).join();
			} catch (CompletionException failure) {
				throw new IOException("WebSocket write failed", failure.getCause());
			}
			count ++;
		}
	}
	
}
