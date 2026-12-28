package mets_r.communication;

import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.websocket.server.WebSocketUpgradeHandler;

import mets_r.ContextCreator;
import mets_r.GlobalVariables;

/** Jetty is started only once the model is ready to accept commands. */
public final class ConnectionManager {
	private Server server;

	public synchronized void startServer() {
		if (server != null) return;
		Server candidate = new Server(GlobalVariables.NETWORK_LISTEN_PORT);
		ContextHandler context = new ContextHandler("/");
		candidate.setHandler(context);
		context.setHandler(WebSocketUpgradeHandler.from(candidate, context, sockets -> {
			sockets.setMaxTextMessageSize(GlobalVariables.NETWORK_MAX_MESSAGE_SIZE);
			sockets.addMapping("/*", (request, response, callback) -> new Connection());
		}));
		try {
			// Publish the server only after Jetty has bound the listening port.
			candidate.start();
			server = candidate;
			ContextCreator.logger.info("WebSocket listening on port {}", GlobalVariables.NETWORK_LISTEN_PORT);
		} catch (Exception failure) {
			try { candidate.stop(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
			throw new IllegalStateException("Could not start simulator WebSocket", failure);
		}
	}

	public synchronized void stopServer() {
		if (server == null) return;
		try {
			server.stop();
		} catch (Exception failure) {
			throw new IllegalStateException("Could not stop simulator WebSocket", failure);
		} finally {
			server = null;
		}
	}
}
