package dev.manestack.service;

import dev.manestack.jooq.generated.tables.records.PokerTableRecord;
import dev.manestack.service.poker.card.GameCard;
import dev.manestack.service.poker.table.GamePlayer;
import dev.manestack.service.poker.table.GameSession;
import dev.manestack.service.poker.table.GameSessionSnapshot;
import dev.manestack.service.poker.table.GameTable;
import dev.manestack.service.socket.WebsocketEvent;
import dev.manestack.service.socket.WebsocketSession;
import dev.manestack.service.user.UserBalance;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.websockets.next.OpenConnections;
import io.quarkus.websockets.next.WebSocketConnection;
import io.smallrye.jwt.auth.principal.JWTParser;
import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.subscription.Cancellable;
import io.smallrye.mutiny.subscription.MultiEmitter;
import io.smallrye.mutiny.tuples.Tuple2;
import io.vertx.core.json.JsonObject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.UpdateSetFirstStep;
import org.jooq.UpdateSetMoreStep;
import dev.manestack.endpoint.ws.GlobalSocket;
import java.security.SecureRandom;
import dev.manestack.service.user.User;
import io.vertx.core.json.JsonArray;
import dev.manestack.jooq.generated.Tables;
import dev.manestack.dto.HandHistoryDTO;
import static org.jooq.impl.DSL.max;


import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import jakarta.enterprise.inject.Instance;


import static dev.manestack.jooq.generated.Tables.POKER_GAME_SESSION;
import static dev.manestack.jooq.generated.Tables.POKER_TABLE;

@ApplicationScoped
public class GameService {
    private static final Logger LOG = Logger.getLogger(UserService.class);
    private final ExecutorService QUERY_THREADS = Executors.newFixedThreadPool(3);
    private static final int CPU_CORES = Runtime.getRuntime().availableProcessors();
    private final ExecutorService GAMEPLAY_THREAD = Executors.newFixedThreadPool(Math.max(8, CPU_CORES * 2));
    private final ExecutorService RESPONSE_SENDER_THREAD = Executors.newFixedThreadPool(Math.max(12, CPU_CORES * 3));
    private final Map<Long, GameTable> TABLES = new ConcurrentHashMap<>();
    private final Map<String, WebsocketSession> SOCKET_SESSIONS = new ConcurrentHashMap<>();
    public static final List<String> BOT_USERNAMES = new ArrayList<>();
    public static final Set<String> USED_BOT_USERNAMES = Collections.synchronizedSet(new HashSet<>());


    private MultiEmitter<? super WebsocketEvent> EVENT_HANDLER_EMITTER;
    private MultiEmitter<? super WebsocketEvent> EVENT_NOTIFIER_EMITTER;
    private Cancellable EVENT_HANDLER_TASK;
    private Cancellable EVENT_NOTIFIER_TASK;
    private Tuple2<LocalDateTime, LocalDateTime> MAINTENANCE_SCHEDULE = Tuple2.of(LocalDateTime.MIN, LocalDateTime.MIN);
    private static final AtomicLong BOT_ID_GEN = new AtomicLong(1_000_000);

    @Inject
    DSLContext context;
    @Inject
    JWTParser jwtParser;
    @Inject
    UserService userService;
    @Inject
    OpenConnections openConnections;
    @Inject
    GlobalSocket globalSocket;
    @Inject
    Instance<GameTable> tableFactory;

  

    public void init(@Observes StartupEvent ignored) {
        fetchTablesFromDB().invoke(tables -> {
                    for (GameTable table : tables) {
                        table.connectToServer(this, userService);
                        TABLES.put(table.getTableId(), table);
                    }
                })
                .subscribe().with(unused -> {
                });

        try (BufferedReader reader = new BufferedReader(new FileReader("./config/botusers.txt"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                BOT_USERNAMES.add(line.trim());
            }
        } catch (IOException e) {
        }

        Multi<WebsocketEvent> eventHandlerMulti = Multi.createFrom().emitter(em -> EVENT_HANDLER_EMITTER = em);

        EVENT_HANDLER_TASK = eventHandlerMulti
                .emitOn(GAMEPLAY_THREAD)
                .call(this::handleMessage)
                .onFailure().recoverWithMulti(() -> eventHandlerMulti)
                .subscribe().with(unused -> {
                        }, failure -> LOG.errorv("Socket open failed: {0}", failure.getMessage()),
                        () -> LOG.infov("Socket open completed"));

        Multi<WebsocketEvent> eventNotifierMulti = Multi.createFrom().emitter(em -> EVENT_NOTIFIER_EMITTER = em);

        EVENT_NOTIFIER_TASK = eventNotifierMulti
                .emitOn(RESPONSE_SENDER_THREAD)
                .call(this::sendMessageToConnection)
                .onFailure().recoverWithMulti(() -> eventNotifierMulti)
                .subscribe().with(unused -> {
                        }, failure -> LOG.errorv("Socket notifier failed: {0}", failure.getMessage()),
                        () -> LOG.infov("Socket notifier completed"));

        Multi<Long> tickMulti = Multi.createFrom().ticks().every(Duration.ofSeconds(1))
                .emitOn(GAMEPLAY_THREAD)
                .onItem().invoke(() -> {
                    LOG.debug("Handling auto actions for all tables");
                    for (GameTable table : TABLES.values()) {
                        try {
                            table.handleAutoActions();
                        } catch (Exception e) {
                            LOG.errorv(e, "Error handling auto actions for table {0}: {1}", table.getTableId(), e.getMessage());
                        }
                    }
                });
        tickMulti
                .onFailure().recoverWithMulti(unused -> tickMulti)
                .subscribe().with(unused -> LOG.debug("Auto action handling completed"), throwable -> LOG.errorv(throwable, "Error in auto action handling check: {0}", throwable.getMessage()));
    }

    public void shutdown(@Observes ShutdownEvent ignored) {
        if (EVENT_HANDLER_TASK != null) {
            EVENT_HANDLER_TASK.cancel();
        }
        if (EVENT_HANDLER_EMITTER != null) {
            EVENT_HANDLER_EMITTER.complete();
        }
        if (EVENT_NOTIFIER_TASK != null) {
            EVENT_NOTIFIER_TASK.cancel();
        }
        if (EVENT_NOTIFIER_EMITTER != null) {
            EVENT_NOTIFIER_EMITTER.complete();
        }
        QUERY_THREADS.shutdown();
        GAMEPLAY_THREAD.shutdown();
        LOG.infov("GameService shutdown completed");
    }

    /*
     * Socket Events
     */
    private void handleConnectedEvent(WebsocketSession session, WebsocketEvent event) {
        // LOG.infov("Received connected event for {0}: {1}", event.getId(), event.getData());
        EVENT_NOTIFIER_EMITTER.emit(event);
    }

    private Uni<Void> handleDisconnectEvent(WebsocketSession session, WebsocketEvent event) {
        if (session.getTable() != null) {
            GameTable gameTable = session.getTable();

            // ✅ If the disconnected user is an admin, don't trigger player disconnect logic
            if (session.getUser() != null && session.getUser().getRole() == User.Role.ADMIN) {
                LOG.infov("Admin {0} disconnected from table {1}. Keeping table and bots intact.",
                        session.getUser().getUsername(), gameTable.getTableName());
                SOCKET_SESSIONS.remove(session.getId());
                return Uni.createFrom().voidItem();
            }

            // Normal players — run disconnect logic
            return gameTable.notifyPlayerDisconnect(session.getUser().getUserId(), session)
                    .invoke(() -> SOCKET_SESSIONS.remove(session.getId()));
        } else {
            SOCKET_SESSIONS.remove(session.getId());
            return Uni.createFrom().voidItem();
        }
    }

    private Uni<Void> handleAuthEvent(WebsocketSession session, WebsocketEvent event) {
        return Uni.createFrom().voidItem()
                .call(() -> {
                    // LOG.infov("Received auth event for {0}: {1}", event.getId(), event.getData());
                    String accessToken = event.getData().getString("accessToken");
                    try {
                        Integer userId = Integer.parseInt(jwtParser.parse(accessToken).getSubject());
                        return userService.fetchUser(userId)
                                .invoke(session::setUser)
                                .chain(() -> userService.fetchUserBalance(userId))
                                // .invoke(() -> LOG.infov("User {0} authenticated", userId))
                                .invoke(userBalance -> sendAuthResponse(session, userBalance));
                    } catch (Exception e) {
                        LOG.errorv("Invalid token: {0}", e.getMessage());
                        return Uni.createFrom().voidItem();
                    }
                });
    }

    public void sendAuthResponse(WebsocketSession session, UserBalance userBalance) {
        EVENT_NOTIFIER_EMITTER.emit(new WebsocketEvent(
                session.getId(),
                "AUTH",
                new JsonObject()
                        .put("user", session.getUser())
                        .put("balance", userBalance.getBalance())
        ));
    }

    private Uni<Void> handleTableEvent(WebsocketSession session, WebsocketEvent event) {
        Long tableId = event.getData().getLong("tableId");
        GameTable.TableAction action = GameTable.TableAction.valueOf(event.getData().getString("action"));
        GameTable table = TABLES.get(tableId);
        if (table == null) {
            throw new RuntimeException("Table not found");
        }
        switch (action) {
            case TAKE_SEAT -> {
            Integer seatNumber = event.getData().getInteger("seatIndex");
            Integer amount = event.getData().getInteger("amount", 0);
            Boolean isBot = event.getData().getBoolean("isBot", false);
            String botName = event.getData().getString("botName");

            if (amount < table.getMinBuyIn() || amount > table.getMaxBuyIn()) {
                LOG.errorv("Invalid buy-in amount {0} for table {1}", amount, tableId);
                throw new RuntimeException("Invalid buy-in amount");
            }

            if (isBot) {
                User botUser = new User();
                botUser.setUserId((int) BOT_ID_GEN.getAndIncrement());
                botUser.setUsername(botName != null ? botName : "Bot");
                botUser.setRole(User.Role.BOT);

                GamePlayer botPlayer = new GamePlayer(botUser, amount);

                return table.takeSeat(seatNumber, botPlayer, null, true)
                        .replaceWithVoid();



            } else {
                return userService.fetchUserBalance(session.getUser().getUserId())
                        .call(userBalance -> {
                            if (userBalance.getBalance() < amount) {
                                LOG.errorv("Insufficient balance for user {0} at table {1}", session.getUser().getUserId(), tableId);
                                EVENT_NOTIFIER_EMITTER.emit(new WebsocketEvent(
                                        event.getId(),
                                        "ERROR",
                                        new JsonObject().put("error", "Insufficient balance")
                                ));
                                return Uni.createFrom().voidItem();
                            }
                            return userService.createOutcomeRecord(session.getUser().getUserId(), -amount, "BUY_IN")
                                    .call(() -> userService.approveOutcomeRecords(session.getUser().getUserId()))
                                    .call(() -> {
                                        GamePlayer gamePlayer = new GamePlayer(session.getUser(), amount);
                                        session.setTable(table);
                                        return table.takeSeat(seatNumber, gamePlayer, session, false);
                                    });
                        })
                        .replaceWithVoid();
            }
        }

            case LEAVE_SEAT -> {
                Integer seatNumber = event.getData().getInteger("seatIndex");
                return table.leaveSeat(session.getUser().getUserId(), session)
                        .invoke(() -> {
                            session.setTable(null);
                            LOG.infov("User {0} left seat {1} at table {2}", event.getId(), seatNumber, tableId);
                            EVENT_NOTIFIER_EMITTER.emit(new WebsocketEvent(
                                    event.getId(),
                                    "TABLE",
                                    new JsonObject()
                                            .put("action", "LEAVE_SEAT")
                                            .put("tableId", tableId)
                                            .put("table", table)
                            ));
                        });
            }
            case RECONNECT -> {
                LOG.infov("User {0} rejoined to table {1}", session.getUser(), tableId);
                session.setTable(table);
                table.subscribe(session, true);
            }
            case SUBSCRIBE -> {
                LOG.infov("User {0} subscribed to table {1}", session.getUser(), tableId);
                session.setTable(table);
                table.subscribe(session, false);
            }
            case RECHARGE -> {
                GamePlayer gamePlayer = table.getSeats().values().stream().filter(Objects::nonNull)
                        .filter(player -> player.getUser().getUserId() == session.getUser().getUserId())
                        .findFirst()
                        .orElse(null);
                Integer amount = event.getData().getInteger("amount", 0);
                if (gamePlayer != null) {
                    return userService.fetchUserBalance(session.getUser().getUserId())
                            .call(userBalance -> {
                                if (userBalance.getBalance() < amount) {
                                    LOG.errorv("Insufficient balance for user {0} at table {1}", session.getUser().getUserId(), tableId);
                                    EVENT_NOTIFIER_EMITTER.emit(new WebsocketEvent(
                                            event.getId(),
                                            "ERROR",
                                            new JsonObject().put("error", "Insufficient balance")
                                    ));
                                    return Uni.createFrom().voidItem();
                                }
                                return userService.createOutcomeRecord(session.getUser().getUserId(), -amount, "RECHARGE")
                                        .invoke(() -> table.notifyPlayerRecharge(session.getUser().getUserId(), amount))
                                        .call(() -> userService.approveOutcomeRecords(session.getUser().getUserId()));
                            })
                            .call(() -> {
                                LOG.infov("User {0} recharged at table {1}", session.getUser().getUserId(), tableId);
                                return Uni.createFrom().voidItem();
                            })
                            .replaceWithVoid();
                } else {
                    LOG.errorv("User {0} is not seated at table {1}", session.getUser().getUserId(), tableId);
                    EVENT_NOTIFIER_EMITTER.emit(new WebsocketEvent(
                            event.getId(),
                            "ERROR",
                            new JsonObject().put("error", "User not seated at table")
                    ));
                }
            }
        }
        return Uni.createFrom().voidItem();
    }

    private Uni<Void> handleGameEvent(WebsocketSession session, WebsocketEvent event) {
        long startTime = System.nanoTime();
        Long tableId = event.getData().getLong("tableId");
        GameSession.ActionType action = GameSession.ActionType.valueOf(event.getData().getString("action"));
        Integer amount = event.getData().getInteger("amount", 0);
        
        LOG.infov("🎮 [GAME ACTION RECEIVED] action=%s, userId=%d, tableId=%d, amount=%d, timestamp=%s",
                action, session != null && session.getUser() != null ? session.getUser().getUserId() : -1, 
                tableId, amount, java.time.LocalDateTime.now());
        
        if (session == null) {
            LOG.errorv("Session not found for {0}", event.getId());
            return Uni.createFrom().voidItem();
        }
        GameTable table = TABLES.get(tableId);
        if (table == null) {
            throw new RuntimeException("Table not found");
        }
        try {
            long beforeAction = System.nanoTime();
            table.receivePlayerAction(session.getUser().getUserId(), action, amount);
            long actionDuration = (System.nanoTime() - beforeAction) / 1_000_000;
            long totalDuration = (System.nanoTime() - startTime) / 1_000_000;
            
            LOG.infov("✅ [ACTION PROCESSED] action=%s, actionTime=%dms, totalTime=%dms", 
                    action, actionDuration, totalDuration);
        } catch (Exception e) {
            LOG.errorv(e, "Failed to process game action {0} for user {1} at table {2}: {3}", action, session.getUser().getUserId(), tableId, e.getMessage());
            EVENT_NOTIFIER_EMITTER.emit(new WebsocketEvent(
                    event.getId(),
                    "ERROR",
                    new JsonObject().put("error", e.getMessage())
            ));
        }
        return Uni.createFrom().voidItem();
    }

    private Uni<Void> handleChatEvent(WebsocketSession session, WebsocketEvent event) {
        LOG.infov("Received chat event for {0}: {1}", event.getId(), event.getData());
        Long tableId = event.getData().getLong("tableId");
        String message = event.getData().getString("message", "");
        if (session == null) {
            LOG.errorv("Session not found for {0}", event.getId());
            return Uni.createFrom().voidItem();
        }
        GameTable table = TABLES.get(tableId);
        if (table == null) {
            throw new RuntimeException("Table not found");
        } else if (session.getUser() == null) {
            LOG.errorv("User not found for session {0}", session.getId());
            return Uni.createFrom().voidItem();
        }
        return Uni.createFrom().voidItem()
                .emitOn(GAMEPLAY_THREAD)
                .invoke(unused -> table.sendChatToParticipants(session.getUser().getUsername(), message));
    }

    private Uni<Void> handleMessage(WebsocketEvent event) {
        return Uni.createFrom().voidItem()
                .call(() -> {
                    WebsocketSession session = SOCKET_SESSIONS.get(event.getId());
                    if (session == null) {
                        LOG.errorv("Session not found for {0}", event.getId());
                        return Uni.createFrom().voidItem();
                    }
                    switch (event.getType()) {
                        case "CONNECTED" -> handleConnectedEvent(session, event);
                        case "DISCONNECTED" -> {
                            return handleDisconnectEvent(session, event);
                        }
                        case "TABLE" -> {
                            return handleTableEvent(session, event);
                        }
                        case "GAME" -> {
                            return handleGameEvent(session, event);
                        }
                        case "AUTH" -> {
                            return handleAuthEvent(session, event);
                        }
                        case "CHAT" -> {
                            return handleChatEvent(session, event);
                        }
                        default -> LOG.infov("Received unknown event for {0}: {1}", event.getId(), event.getData());
                    }
                    return Uni.createFrom().voidItem();
                })
                .onFailure().recoverWithUni(throwable -> {
                    LOG.errorv(throwable, "Error handling event {0}: {1}", event.getId(), throwable.getMessage());
                    EVENT_NOTIFIER_EMITTER.emit(new WebsocketEvent(
                            event.getId(),
                            "ERROR",
                            new JsonObject().put("error", throwable.getMessage())
                    ));
                    return Uni.createFrom().voidItem();
                });
    }

    public void sendWebsocketEvent(WebsocketEvent event) {
        EVENT_NOTIFIER_EMITTER.emit(event);
    }

    private Uni<Void> sendMessageToConnection(WebsocketEvent event) {
        try {
            Optional<WebSocketConnection> optionalConnection = openConnections.findByConnectionId(event.getId());
            if (optionalConnection.isPresent()) {
                WebSocketConnection connection = optionalConnection.get();
                return connection.sendText(event)
                        .ifNoItem().after(Duration.ofSeconds(2)).fail()
                        .onFailure().recoverWithUni(throwable -> Uni.createFrom().voidItem());
            } else {
                // LOG.infov("Cannot send event to stale connection: {0}", event.getId());
                return Uni.createFrom().voidItem();
            }
        } catch (Exception e) {
            LOG.errorv(e, "Failed to send event {0} to connection {1}: {2}", event.getType(), event.getId(), e.getMessage());
            return Uni.createFrom().voidItem();
        }
    }

    public void notifyBalanceUpdate(Integer userId, UserBalance userBalance) {
        for (GameTable table : TABLES.values()) {
            table.notifyBalanceUpdate(userId, userBalance);
        }
        GlobalSocket.sendBalanceUpdate(userId, userBalance);
    }

    /*
     * Websocket Event Emitters
     */

    public void handleOnConnectEvent(String id) {
        // LOG.infov("Received connection event for {0}", id);
        SOCKET_SESSIONS.put(id, new WebsocketSession(id));
        addWebsocketEventToQueue(id, new WebsocketEvent(
                id,
                "CONNECTED",
                new JsonObject()
        ));
    }

    public void handleOnCloseEvent(String id) {
        // LOG.infov("Received close event for {0}", id);
        addWebsocketEventToQueue(id, new WebsocketEvent(
                id,
                "DISCONNECTED",
                new JsonObject()
        ));
    }

    public void addWebsocketEventToQueue(String id, WebsocketEvent event) {
        event.setId(id);
        EVENT_HANDLER_EMITTER.emit(event);
    }

    /*
     * CRUD Operations
     */

    public Uni<Collection<GameTable>> fetchTablesFromDB() {
        return Uni.createFrom().voidItem()
                .emitOn(QUERY_THREADS)
                .map(unused -> {
                    return context.selectFrom(POKER_TABLE)
                            .fetch()
                            .stream()
                            .map(record -> {
                                GameTable table = tableFactory.get();
                                table.loadFromRecord(record);  
                                return table;
                            })
                            .toList();
                });
    }

    
    public Uni<Collection<GameTable>> fetchTables() {
        Collection<GameTable> memoryTables = TABLES.values();

        if (!memoryTables.isEmpty()) {
            LOG.infov("Fetching tables from memory, count={0}", memoryTables.size());
            return Uni.createFrom().item(memoryTables)
                    .emitOn(QUERY_THREADS);
        }

        LOG.info("Memory empty, fetching tables from DB");
        return fetchTablesFromDB()
                .onItem().invoke(dbTables -> {
                    LOG.infov("Fetched {0} tables from DB, populating memory", dbTables.size());
                    dbTables.forEach(table -> TABLES.put(table.getTableId(), table));
                })
                .emitOn(QUERY_THREADS);
    }
   
    public Uni<GameTable> fetchTableBySecureId(String secureId) {
        return TABLES.values().stream()
                    .filter(t -> t.getSecureId().equals(secureId))
                    .findFirst()
                    .map(table -> Uni.createFrom().item(table))
                    .orElse(Uni.createFrom().nullItem());
    }

    public Uni<GameTable> fetchTableById(Long tableId) {
        GameTable table = TABLES.get(tableId);
        if (table != null) {
            return Uni.createFrom().item(table);
        }
        return Uni.createFrom().nullItem();
    }

    public Uni<GameTable> createTable(Integer userId, GameTable table) {

        LOG.infov("Creating table '{0}' with rakePercent={1}", table.getTableName(), table.getRakePercent());

        return Uni.createFrom().voidItem()
                .emitOn(QUERY_THREADS)
                .map(unused -> {
                    table.validateCreate();

                    PokerTableRecord pokerTableRecord = context.insertInto(POKER_TABLE)
                            .set(POKER_TABLE.TABLE_NAME, table.getTableName())
                            .set(POKER_TABLE.MAX_PLAYERS, table.getMaxPlayers())
                            .set(POKER_TABLE.BIG_BLIND, table.getBigBlind())
                            .set(POKER_TABLE.SMALL_BLIND, table.getSmallBlind())
                            .set(POKER_TABLE.MIN_BUY_IN, table.getMinBuyIn())
                            .set(POKER_TABLE.MAX_BUY_IN, table.getMaxBuyIn())
                            .set(POKER_TABLE.VARIANT, table.getGameVariant())
                            .set(POKER_TABLE.RAKE_PERCENT, BigDecimal.valueOf(table.getRakePercent())) 
                            .set(POKER_TABLE.CREATED_AT, OffsetDateTime.now())
                            .set(POKER_TABLE.CREATED_BY, userId)
                            .returning(POKER_TABLE.TABLE_ID)
                            .fetchOne();


                    if (pokerTableRecord != null) {
                        table.setTableId(pokerTableRecord.getTableId());
                        table.setCreatedAt(pokerTableRecord.getCreatedAt());
                        table.setCreatedBy(pokerTableRecord.getCreatedBy());

                        // Generate an 8-character secure ID
                        UUID secureId = UUID.randomUUID();
                        table.setSecureId(secureId.toString());
                        context.update(POKER_TABLE)
                            .set(POKER_TABLE.SECURE_ID, secureId.toString())
                            .where(POKER_TABLE.TABLE_ID.eq(table.getTableId()))
                            .execute();

                        TABLES.put(table.getTableId(), table);
                        table.connectToServer(this, userService);

                        return table;
                    } else {
                        LOG.errorv("Failed to create table {0}", table.getTableName());
                        throw new RuntimeException("Failed to create table");
                    }
                });
    }

    public Uni<GameTable> updateTable(GameTable table) {
        return Uni.createFrom().voidItem()
                .emitOn(QUERY_THREADS)
                .map(unused -> {
                    UpdateSetFirstStep<?> update = context.update(POKER_TABLE);
                    UpdateSetMoreStep<?> updateSetMoreStep = null;
                    if (table.getTableName() != null)
                        updateSetMoreStep = update.set(POKER_TABLE.TABLE_NAME, table.getTableName());
                    if (table.getMaxPlayers() != null)
                        updateSetMoreStep = updateSetMoreStep != null ? updateSetMoreStep.set(POKER_TABLE.MAX_PLAYERS, table.getMaxPlayers()) : update.set(POKER_TABLE.MAX_PLAYERS, table.getMaxPlayers());
                    if (table.getBigBlind() != null)
                        updateSetMoreStep = updateSetMoreStep != null ? updateSetMoreStep.set(POKER_TABLE.BIG_BLIND, table.getBigBlind()) : update.set(POKER_TABLE.BIG_BLIND, table.getBigBlind());
                    if (table.getSmallBlind() != null)
                        updateSetMoreStep = updateSetMoreStep != null ? updateSetMoreStep.set(POKER_TABLE.SMALL_BLIND, table.getSmallBlind()) : update.set(POKER_TABLE.SMALL_BLIND, table.getSmallBlind());
                    if (table.getMinBuyIn() != null)
                        updateSetMoreStep = updateSetMoreStep != null ? updateSetMoreStep.set(POKER_TABLE.MIN_BUY_IN, table.getMinBuyIn()) : update.set(POKER_TABLE.MIN_BUY_IN, table.getMinBuyIn());
                    if (table.getMaxBuyIn() != null)
                        updateSetMoreStep = updateSetMoreStep != null ? updateSetMoreStep.set(POKER_TABLE.MAX_BUY_IN, table.getMaxBuyIn()) : update.set(POKER_TABLE.MAX_BUY_IN, table.getMaxBuyIn());
                    if (table.getGameVariant() != null) 
                        updateSetMoreStep = updateSetMoreStep != null ? updateSetMoreStep.set(POKER_TABLE.VARIANT, table.getGameVariant()): update.set(POKER_TABLE.VARIANT, table.getGameVariant());
                    if (updateSetMoreStep == null) {
                        LOG.errorv("No fields to update for table {0}", table.getTableName());
                        throw new RuntimeException("No fields to update");
                    }
                    GameTable updatedTable = updateSetMoreStep
                            .where(POKER_TABLE.TABLE_ID.eq(table.getTableId()))
                            .returning()
                            .fetchOneInto(GameTable.class);

                    if (updatedTable != null) {
                        LOG.infov("Updated table {0}", table.getTableName());
                        TABLES.put(table.getTableId(), updatedTable);
                        updatedTable.connectToServer(this, userService);
                        return updatedTable;
                    } else {
                        LOG.errorv("Failed to update table {0}", table.getTableName());
                        throw new RuntimeException("Failed to update table");
                    }
                });
    }

    public Uni<Void> deleteTable(Long tableId, Integer userId) {
        return Uni.createFrom().voidItem()
                .emitOn(QUERY_THREADS)
                .map(unused -> {
                    LOG.infov("User {0} is deleting table {1}", userId, tableId);
                    // Delete poker hand history first to avoid foreign key constraint violation
                    context.deleteFrom(Tables.POKER_HAND_HISTORY)
                            .where(Tables.POKER_HAND_HISTORY.TABLE_ID.eq(tableId.intValue()))
                            .execute();
                    context.deleteFrom(POKER_TABLE)
                            .where(POKER_TABLE.TABLE_ID.eq(tableId))
                            .execute();
                    TABLES.remove(tableId);
                    LOG.infov("Deleted table {0}", tableId);
                    return null;
                });
    }
    public Uni<List<GameSessionSnapshot>> fetchGameSessionSnapshots(Integer tableId) {
        return Uni.createFrom().voidItem()
                .emitOn(QUERY_THREADS)
                .chain(() -> {
                    GameTable table = TABLES.get(Long.valueOf(tableId));
                    if (table == null) {
                        LOG.errorv("Table not found for ID: {0}", tableId);
                        return Uni.createFrom().failure(new RuntimeException("Table not found"));
                    }
                    List<GameSessionSnapshot> snapshots = new ArrayList<>();
                    context.selectFrom(POKER_GAME_SESSION)
                            .where(POKER_GAME_SESSION.TABLE_ID.eq(tableId))
                            .orderBy(POKER_GAME_SESSION.CREATE_DATE.desc())
                            .fetch()
                            .forEach(session -> {
                                LOG.infov("Added game session {0} to table {1}", session.getSessionId(), tableId);
                                GameSessionSnapshot snapshot = new GameSessionSnapshot();
                                snapshot.setSessionId(session.getSessionId());
                                snapshot.setTableId(session.getTableId());
                                snapshot.setDetails(new JsonObject(session.getDetails().data()));
                                snapshot.setCreateDate(session.getCreateDate());
                                snapshots.add(snapshot);
                            });
                    return Uni.createFrom().item(snapshots);
                });
    }

    public Uni<Void> kickPlayerFromTable(Long tableId, Integer userId) {
        return Uni.createFrom().voidItem()
                .emitOn(GAMEPLAY_THREAD)
                .call(() -> {
                    LOG.infov("Kicking player {0} from table {1}", userId, tableId);
                    GameTable table = TABLES.get(tableId);
                    if (table != null) {
                        return table.kickPlayerForce(userId);
                    }
                    return Uni.createFrom().voidItem();
                })
                .onFailure().invoke(throwable -> {
                    LOG.errorv(throwable, "Failed to kick");
                });
    }

    public Uni<GameSessionSnapshot> createGameSessionSnapshot(String sessionId, Integer tableId, JsonObject details) {
        return Uni.createFrom().voidItem()
                .emitOn(QUERY_THREADS)
                .map(unused -> {
                    GameTable table = TABLES.get(Long.valueOf(tableId));
                    if (table == null) {
                        LOG.errorv("Table not found for ID: {0}", tableId);
                        throw new RuntimeException("Table not found");
                    }
                    GameSessionSnapshot gameSession = new GameSessionSnapshot();
                    gameSession.setSessionId(sessionId);
                    gameSession.setTableId(tableId);
                    gameSession.setDetails(details);
                    gameSession.setCreateDate(OffsetDateTime.now());
                    context.insertInto(POKER_GAME_SESSION)
                            .set(POKER_GAME_SESSION.SESSION_ID, sessionId)
                            .set(POKER_GAME_SESSION.TABLE_ID, tableId)
                            .set(POKER_GAME_SESSION.CREATE_DATE, OffsetDateTime.now())
                            .set(POKER_GAME_SESSION.DETAILS, JSONB.valueOf(gameSession.getDetails().encode()))
                            .returning(POKER_GAME_SESSION.SESSION_ID)
                            .fetchOne();
                    LOG.infov("Created game session for table {0}", tableId);
                    return gameSession;
                });
    }

    public Tuple2<LocalDateTime, LocalDateTime> getMaintenanceSchedule() {
        return MAINTENANCE_SCHEDULE;
    }

    public Uni<Void> scheduleMaintenanceSchedule(Integer userId, LocalDateTime start, LocalDateTime end) {
        return userService.fetchUser(userId)
                .emitOn(QUERY_THREADS)
                .map(user -> {
                    MAINTENANCE_SCHEDULE = Tuple2.of(start, end);
                    LOG.infov("Maintenance schedule set from {0} to {1} by {2}", start, end, user.getUsername());
                    return null;
                });
    }

    public void notifyJackpotWin(Integer userId, BigDecimal jackpotAmount) {
        JsonObject payload = new JsonObject()
                .put("type", "JACKPOT_WIN")
                .put("userId", userId)
                .put("amount", jackpotAmount);

        GlobalSocket.sendToUser(userId, payload.encode());

        JsonObject announce = new JsonObject()
                .put("type", "JACKPOT_ANNOUNCEMENT")
                .put("winnerUserId", userId)
                .put("amount", jackpotAmount);

        GlobalSocket.broadcast(announce.encode());
    }

    public static String generateShortId(int length) {
        final String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        SecureRandom random = new SecureRandom();
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(chars.charAt(random.nextInt(chars.length())));
        }
        return sb.toString();
    }

    public Uni<Void> saveHandHistory(GameSession gameSession) {
        return Uni.createFrom().voidItem()
                .emitOn(QUERY_THREADS)
                .map(unused -> {
                    GameTable table = gameSession.getTable();

                    Long lastHand = context
                            .select(max(Tables.POKER_HAND_HISTORY.HAND_NUMBER))
                            .from(Tables.POKER_HAND_HISTORY)
                            .where(Tables.POKER_HAND_HISTORY.TABLE_ID.eq(table.getTableId().intValue()))
                            .fetchOneInto(Long.class);

                    long handNumber = (lastHand == null ? 1 : lastHand + 1);

                    List<GamePlayer> winners = gameSession.getOriginalPlayerList().stream()
                            .filter(GamePlayer::isWinner)
                            .toList();

                    if (winners.isEmpty()) {
                        LOG.infov("No winners to save for hand {0} at table {1}", handNumber, table.getTableId());
                        return null;
                    }

                    for (GamePlayer winner : winners) {
                        JsonArray holeCardsJson = GameCard.toJsonArray(winner.getHoleCards(), false);
                        List<GameCard> revealedCards = gameSession.getCommunityCards().stream()
                                .filter(card -> !card.isSecret())
                                .toList();
                        JsonArray communityCardsJson = GameCard.toJsonArray(revealedCards, false);

                        context.insertInto(Tables.POKER_HAND_HISTORY)
                                .set(Tables.POKER_HAND_HISTORY.TABLE_ID, table.getTableId().intValue())
                                .set(Tables.POKER_HAND_HISTORY.HAND_NUMBER, handNumber) // <-- CORRECT NUMBER
                                .set(Tables.POKER_HAND_HISTORY.WINNER_USER_ID, winner.getUser().getUserId())
                                .set(Tables.POKER_HAND_HISTORY.WINNER_USERNAME, winner.getUser().getUsername())
                                .set(Tables.POKER_HAND_HISTORY.WINNING_HOLE_CARDS, JSONB.valueOf(holeCardsJson.encode()))
                                .set(Tables.POKER_HAND_HISTORY.WINNING_COMMUNITY_CARDS, JSONB.valueOf(communityCardsJson.encode()))
                                .set(Tables.POKER_HAND_HISTORY.WINNINGS, winner.getWinnings())
                                .set(Tables.POKER_HAND_HISTORY.CREATED_AT, LocalDateTime.now())
                                .execute();
                    }

                    return null;
                });
    }

    public Uni<List<HandHistoryDTO>> getHandHistory(Long tableId, int limit, int offset) {
        if (limit <= 0) limit = 10;
        if (offset < 0) offset = 0;

        return Uni.createFrom().item(
                context.selectFrom(Tables.POKER_HAND_HISTORY)
                    .where(Tables.POKER_HAND_HISTORY.TABLE_ID.eq(tableId.intValue()))
                    .orderBy(Tables.POKER_HAND_HISTORY.CREATED_AT.desc())
                    .limit(limit)
                    .offset(offset)
                    .fetch()
        ).map(records -> records.stream().map(r -> {
            List<GameCard> holeCards = GameCard.fromJsonArray(new JsonArray(r.getWinningHoleCards().data()));
            List<GameCard> communityCards = GameCard.fromJsonArray(new JsonArray(r.getWinningCommunityCards().data()));

            return new HandHistoryDTO(
                r.getHandNumber(),
                r.getWinnerUserId(),
                r.getWinnerUsername(),
                holeCards,
                communityCards,
                r.getWinnings().doubleValue()
            );
        }).toList());
    }



}
