package dev.manestack.endpoint.ws;

import dev.manestack.dto.ChatMessageDTO;
import dev.manestack.service.ChatService;
import dev.manestack.service.user.UserBalance;
import io.quarkus.websockets.next.*;
import io.smallrye.jwt.auth.principal.JWTParser;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.jboss.logging.Logger;
import io.vertx.core.json.JsonObject;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@WebSocket(path = "/ws/global")
@Singleton
public class GlobalSocket {

    private static final Logger LOG = Logger.getLogger(GlobalSocket.class);

    private final Map<String, WebSocketConnection> sessions = new ConcurrentHashMap<>();
    private final Map<String, Integer> userIds = new ConcurrentHashMap<>();
    private static final Map<Integer, WebSocketConnection> userConnections = new ConcurrentHashMap<>();

    // NEW — store user roles (ADMIN or USER)
    private final Map<Integer, String> userRoles = new ConcurrentHashMap<>();

    @Inject
    JWTParser jwtParser;

    @Inject
    ChatService chatService;

    @OnOpen
    public void onOpen(WebSocketConnection connection) {
        LOG.infof("Connection opened: %s", connection.id());
        sessions.put(connection.id(), connection);
        connection.sendText("{\"type\":\"CONNECTED\"}");

        // Send recent chat messages
        List<ChatMessageDTO> recentMessages = chatService.getRecentMessages(5);
        for (ChatMessageDTO msg : recentMessages) {
            sendJson(connection, "CHAT_MESSAGE", new JsonObject()
                    .put("id", msg.getId())
                    .put("userId", msg.getUserId())
                    .put("username", msg.getUsername())
                    .put("message", msg.getMessage())
                    .put("createdAt", msg.getCreatedAt().toString())
            );
        }

        LOG.infov("Sending {0} recent chat messages to connection {1}",
                recentMessages.size(), connection.id());
    }

    @OnClose
    public void onClose(WebSocketConnection connection) {
        LOG.infof("Connection closed: %s", connection.id());
        sessions.remove(connection.id());
        Integer userId = userIds.remove(connection.id());
        if (userId != null) {
            userConnections.remove(userId);
            userRoles.remove(userId);
        }
    }

    @OnTextMessage
    public void onTextMessage(WebSocketConnection connection, String message) {
        try {
            JsonObject json = new JsonObject(message);
            String type = json.getString("type").toUpperCase();

            switch (type) {
                case "AUTH" -> handleAuth(connection, json);
                case "CHAT_MESSAGE" -> handleChatMessage(connection, json);
                case "PING" -> connection.sendText("{\"type\":\"PONG\"}");
                default -> connection.sendText("{\"type\":\"UNKNOWN_EVENT\"}");
            }
        } catch (Exception e) {
            LOG.error("Error processing message", e);
            connection.close();
        }
    }

    // ---------- AUTH + ROLE LOGIC ----------
    private void handleAuth(WebSocketConnection connection, JsonObject json) {
        String token = json.getString("token");
        try {
            var jwt = jwtParser.parse(token);
            String sub = jwt.getClaim("sub");
            int userId = Integer.parseInt(sub);

            // NEW — read "role" field from JWT token
            String role = jwt.getClaim("role");
            if (role == null) role = "USER";

            userIds.put(connection.id(), userId);
            userConnections.put(userId, connection);
            userRoles.put(userId, role);

            connection.sendText("{\"type\":\"AUTH_SUCCESS\"}");

            LOG.infof("User %d authenticated (role=%s) on connection %s",
                    userId, role, connection.id());

        } catch (Exception e) {
            connection.sendText("{\"type\":\"AUTH_FAILED\"}");
            LOG.warnf("Authentication failed for connection %s", connection.id());
            connection.close();
        }
    }

    private boolean isAdmin(Integer userId) {
        String role = userRoles.get(userId);
        return role != null && role.equalsIgnoreCase("ADMIN");
    }

    // ---------- CHAT ----------
    private void handleChatMessage(WebSocketConnection connection, JsonObject json) {
        Integer userId = userIds.get(connection.id());
        if (userId == null) {
            connection.sendText("{\"type\":\"AUTH_REQUIRED\"}");
            return;
        }

        JsonObject data = json.getJsonObject("data");
        ChatMessageDTO chatMessage = new ChatMessageDTO();
        chatMessage.setUserId(userId);
        chatMessage.setUsername(data.getString("username"));
        chatMessage.setMessage(data.getString("message"));
        chatMessage.setId((int) System.currentTimeMillis());
        chatMessage.setCreatedAt(java.time.LocalDateTime.now());

        chatService.saveMessage(chatMessage);

        broadcastJson("CHAT_MESSAGE", new JsonObject()
                .put("id", chatMessage.getId())
                .put("userId", chatMessage.getUserId())
                .put("username", chatMessage.getUsername())
                .put("message", chatMessage.getMessage())
                .put("createdAt", chatMessage.getCreatedAt().toString())
        );
    }

    // ---------- BALANCE UPDATE ----------
    public static void sendBalanceUpdate(Integer userId, UserBalance userBalance) {
        JsonObject msg = new JsonObject()
                .put("type", "BALANCE_UPDATE")
                .put("data", new JsonObject()
                        .put("userId", userId)
                        .put("balance", userBalance.getBalance())
                );

        sendToUser(userId, msg.toString());
    }

    // ---------- ADMIN BROADCAST ----------
    public void broadcastToAdmins(String message) {
        for (Map.Entry<Integer, WebSocketConnection> entry : userConnections.entrySet()) {
            Integer id = entry.getKey();
            WebSocketConnection conn = entry.getValue();

            if (conn.isOpen() && isAdmin(id)) {
                try {
                    conn.sendTextAndAwait(message);
                } catch (Exception e) {
                    LOG.error("Error sending admin message to user " + id, e);
                }
            }
        }
    }

    // ---------- DEPOSIT NOTIFICATION ----------
    public void sendDepositNotification(Integer userId, Integer amount, String type) {
        JsonObject msg = new JsonObject()
                .put("type", "ADMIN_DEPOSIT_NOTIFICATION")
                .put("data", new JsonObject()
                        .put("userId", userId)
                        .put("amount", amount)
                        .put("depositType", type)
                );

        broadcastToAdmins(msg.toString());
    }

    // ---------- UTILS ----------
    public static void sendToUser(Integer userId, String message) {
        WebSocketConnection conn = userConnections.get(userId);
        if (conn != null && conn.isOpen()) {
            try {
                conn.sendTextAndAwait(message);
            } catch (Exception e) {
                Logger.getLogger(GlobalSocket.class)
                        .error("Error sending message to user " + userId, e);
            }
        }
    }

    private void sendJson(WebSocketConnection connection, String type, JsonObject data) {
        JsonObject msg = new JsonObject().put("type", type).put("data", data);
        try {
            connection.sendTextAndAwait(msg.toString());
        } catch (Exception e) {
            LOG.error("Error sending message", e);
        }
    }

    private void broadcastJson(String type, JsonObject data) {
        JsonObject msg = new JsonObject().put("type", type).put("data", data);
        for (WebSocketConnection conn : userConnections.values()) {
            if (conn.isOpen()) {
                try {
                    conn.sendTextAndAwait(msg.toString());
                } catch (Exception e) {
                    LOG.error("Error broadcasting message", e);
                }
            }
        }
    }

    public static void broadcast(String message) {
        for (WebSocketConnection conn : userConnections.values()) {
            if (conn.isOpen()) {
                try {
                    conn.sendTextAndAwait(message);
                } catch (Exception e) {
                    LOG.error("Error broadcasting message", e);
                }
            }
        }
    }
}
