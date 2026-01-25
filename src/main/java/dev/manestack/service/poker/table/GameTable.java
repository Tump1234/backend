package dev.manestack.service.poker.table;

import com.fasterxml.jackson.annotation.JsonIgnore;

import dev.manestack.jooq.generated.tables.records.PokerTableRecord;
import dev.manestack.service.GameService;
import dev.manestack.service.UserService;
import dev.manestack.service.poker.card.GameCard;
import dev.manestack.service.poker.card.GameHand;
import dev.manestack.service.poker.card.GameVariant;
import dev.manestack.service.socket.WebsocketEvent;
import dev.manestack.service.socket.WebsocketSession;
import dev.manestack.service.user.User;
import dev.manestack.service.user.UserBalance;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonObject;
import org.jboss.logging.Logger;
import io.vertx.core.json.JsonArray;
import dev.manestack.service.poker.table.GameSession.ActionType; 
import jakarta.enterprise.context.Dependent;
import jakarta.inject.Inject;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
@Dependent
public class GameTable {
    private static final Logger LOG = Logger.getLogger(GameTable.class);
    private Long tableId;
    private String tableName;
    private Integer maxPlayers;
    private Integer bigBlind;
    private Integer smallBlind;
    private Integer minBuyIn;
    private Integer maxBuyIn;
    private OffsetDateTime createdAt;
    private Integer createdBy;
    private GameSession currentGameSession = null;
    private Integer currentDealer = 0;
    private final Map<Integer, GamePlayer> seats = new ConcurrentHashMap<>();
    @JsonIgnore
    private final Map<String, WebsocketSession> involvedSessions = new ConcurrentHashMap<>();
    private String variant = GameVariant.TEXAS.name();
    private String secureId;
    private double rakePercent = 0.01;
    private int totalRakeCollected = 0; 
    private static final Integer TIMEOUT_SECONDS = 30;
    
    @Inject
    GameService gameService;

    @Inject
    UserService userService;

    public void validateCreate() {
        if (tableName == null || tableName.isEmpty()) {
            throw new IllegalArgumentException("Table name cannot be null or empty");
        }
        if (maxPlayers == null || maxPlayers <= 0) {
            throw new IllegalArgumentException("Max players must be greater than 0");
        }
        if (bigBlind == null || bigBlind <= 0) {
            throw new IllegalArgumentException("Big blind must be greater than 0");
        }
        if (smallBlind == null || smallBlind <= 0) {
            throw new IllegalArgumentException("Small blind must be greater than 0");
        }
        if (minBuyIn == null || minBuyIn <= 0) {
            throw new IllegalArgumentException("Min buy-in must be greater than 0");
        }
        if (maxBuyIn == null || maxBuyIn <= 0) {
            throw new IllegalArgumentException("Max buy-in must be greater than 0");
        }
    }

    public void connectToServer(GameService gameService, UserService userService) {
        if (this.gameService == null) this.gameService = gameService;
        if (this.userService == null) this.userService = userService;
    }

    public Uni<Void> takeSeat(int seatNumber, GamePlayer gamePlayer, WebsocketSession session, boolean isBot) {
        // Check if the seat is already taken
        if (seats.containsKey(seatNumber)) {
            throw new IllegalArgumentException("Seat " + seatNumber + " is already taken");
        }

        int userId = gamePlayer.getUser().getUserId();
        boolean isAdminOrBot = gamePlayer.getUser().getRole() == User.Role.ADMIN
                                || gamePlayer.getUser().getRole() == User.Role.BOT;

        // Check if the player is already seated
        boolean alreadySeated = seats.values().stream()
                .filter(Objects::nonNull)
                .anyMatch(player -> player.getUser().getUserId() == userId);

        if (!isAdminOrBot && alreadySeated) {
            throw new IllegalArgumentException("Player is already seated at this table");
        }

        // Assign the seat
        seats.put(seatNumber, gamePlayer);
        gamePlayer.setBot(isBot);
        gamePlayer.setSeatId(seatNumber);
        gamePlayer.setTimeoutActed(false);
        gamePlayer.setDisconnected(false);
        gamePlayer.setSittingOut(false);

        // Add session if present
        if (session != null) {
            involvedSessions.put(session.getId(), session);
        }

        // Notify all participants
        sendTableUpdateToParticipants(
            "TAKE_SEAT",
            currentGameSession != null ? currentGameSession.getCommunityCards() : List.of()
        );

        // Auto-start game if enough players
        if (currentGameSession == null) {
            long activePlayers = seats.values().stream()
                    .filter(Objects::nonNull)
                    .filter(p -> p.getStack() > 0)
                    .count();
            if (activePlayers >= 2) startGame();
        }

        return Uni.createFrom().voidItem();
    }


    public void subscribe(WebsocketSession session, boolean isRejoin) {
        involvedSessions.put(session.getId(), session);
        session.setTable(this);

        GamePlayer thisPlayer = seats.values().stream()
                .filter(player -> player != null && player.getUser().getUserId() == session.getUser().getUserId())
                .findFirst()
                .orElse(null);

        if (thisPlayer != null && isRejoin) {
            thisPlayer.setDisconnected(false);
            thisPlayer.setTimeoutActed(false);
            thisPlayer.setSittingOut(false);
        }

        if (gameService == null) {
            LOG.infov("⚠ GameTable.subscribe(): gameService is NULL for tableId {0}", tableId);
            return;
        }

        gameService.sendWebsocketEvent(new WebsocketEvent(
                session.getId(),
                "TABLE",
                new JsonObject()
                        .put("action", "SUBSCRIBE")
                        .put("tableId", tableId)
                        .put("table", this)
                        .put("session", createSessionData(thisPlayer, currentGameSession != null ? currentGameSession.getCommunityCards() : List.of()))
        ));

        if (thisPlayer != null) {
            sendTableUpdateToParticipants("RECONNECT", currentGameSession != null ? currentGameSession.getCommunityCards() : List.of());
            startGame();
        }
    }

    public JsonObject createSessionData(GamePlayer thisPlayer, List<GameCard> communityCards) {
        JsonObject sessionData = new JsonObject();

        boolean isAdmin = thisPlayer != null && User.Role.ADMIN.equals(thisPlayer.getUser().getRole());

        if (currentGameSession != null) {
            GamePlayer current = currentGameSession.getCurrentPlayer();
            sessionData.put("turnPlayer", currentGameSession.getCurrentPlayer() != null ? currentGameSession.getCurrentPlayer().getUser() : null);
            sessionData.put("turnPlayerSeat", current != null ? current.getSeatId() : null);
            sessionData.put("currentBets", currentGameSession.getPlayerBets());
            sessionData.put("state", currentGameSession.getState().name());
            sessionData.put("communityCards", communityCards);
            sessionData.put("currentPlayerSeat", current != null ? current.getSeatId() : null);
            sessionData.put("bigBlindSeatIndex", currentGameSession.getBigBlindSeatIndex());
            sessionData.put("smallBlindSeatIndex", currentGameSession.getSmallBlindSeatIndex());
            sessionData.put("dealerSeatIndex", currentGameSession.getDealerSeatIndex());
            sessionData.put("gameVariant", this.variant);
            sessionData.put("turnStartTime", current != null && current.getTurnStartDate() != null 
                ? current.getTurnStartDate().toString() 
                : null
            );
        }

        Map<Integer, JsonObject> serializedPlayersMap = new HashMap<>();
        if (currentGameSession != null) {
            for (GamePlayer player : currentGameSession.getOriginalPlayerList()) {
                serializedPlayersMap.put(player.getSeatId(), serializePlayer(player));
            }
        }

        JsonObject seatsData = new JsonObject();
        Map<Integer, List<GameCard>> hiddenHoleCards = new HashMap<>();
        int numHoleCards = "OMAHA".equals(this.variant) ? 4 : 2;

      
        for (Map.Entry<Integer, GamePlayer> entry : seats.entrySet()) {
            GamePlayer gamePlayer = entry.getValue();
            if (gamePlayer != null) {
                if (gamePlayer.isInHand() && !gamePlayer.getHoleCards().isEmpty()) {
                    if (isAdmin || gamePlayer.isRevealApproved()) {
                        hiddenHoleCards.put(entry.getKey(), gamePlayer.getHoleCards());
                    } else if (!gamePlayer.isSittingOut()) {
                        List<GameCard> hiddenCards = new ArrayList<>();
                            for (int j = 0; j < numHoleCards; j++) {
                            hiddenCards.add(new GameCard(true));
                        }
                        hiddenHoleCards.put(entry.getKey(), hiddenCards);
                    }
                }

                JsonObject seatInfo = new JsonObject()
                        .put("stack", gamePlayer.getStack())
                        .put("isFolded", gamePlayer.isFolded())
                        .put("isSittingOut", gamePlayer.isSittingOut())
                        .put("isDisconnected", gamePlayer.isDisconnected());

                seatsData.put(entry.getKey().toString(), seatInfo);
            }
        }

        Map<Integer, List<GameCard>> personalCards = new HashMap<>(hiddenHoleCards);
        if (thisPlayer != null && thisPlayer.isInHand() && !thisPlayer.isSittingOut()) {
            personalCards.put(thisPlayer.getSeatId(), thisPlayer.getHoleCards());
        }

        sessionData.put("holeCards", personalCards);
        sessionData.put("seats", seatsData);

        if (serializedPlayersMap.size() > 0) {
            JsonObject playersJson = new JsonObject();
            serializedPlayersMap.forEach((seatId, json) -> playersJson.put(seatId.toString(), json));
            sessionData.put("players", playersJson);
        }

        if (isAdmin && currentGameSession != null) {
            sessionData.put("destinedCommunityCards", currentGameSession.getDestinedCommunityCardList());
        }

        return sessionData;
    }

    public void notifyPlayerRecharge(Integer userId, int amount) {
        GamePlayer gamePlayer = seats.values().stream()
                .filter(player -> player != null && player.getUser().getUserId() == userId)
                .findFirst()
                .orElse(null);

        if (gamePlayer != null) {
            gamePlayer.setInHand(false);
            gamePlayer.addToStack(amount);
            gamePlayer.setAllIn(false);
            gamePlayer.setNoBalanceStartDate(null);

            userService.fetchUserBalance(userId)
                    .subscribe().with(userBalance -> gameService.notifyBalanceUpdate(userId, userBalance));

            sendTableUpdateToParticipants("RECHARGE", currentGameSession != null ? currentGameSession.getCommunityCards() : List.of());

            LOG.infov("Player {0} recharged {1} at table {2}", gamePlayer.getUser().getUsername(), amount, tableName);

            if (currentGameSession == null) {
                long nonNullPlayers = seats.values().stream()
                        .filter(Objects::nonNull)
                        .filter(player -> player.getStack() > 0)
                        .count();
                if (nonNullPlayers >= 2) {
                    startGame();
                }
            }
        }
    }

    public void unsubscribe(WebsocketSession session) {
        involvedSessions.remove(session.getId());
        session.setTable(null);
    }

    public Uni<Void> notifyPlayerDisconnect(Integer userId, WebsocketSession session) {
        unsubscribe(session);
        LOG.infov("Player {0} disconnected from table {1}", userId, tableName);
        GamePlayer gamePlayer = seats.values().stream().filter(player -> player != null && player.getUser().getUserId() == userId)
                .findFirst()
                .orElse(null);
        if (gamePlayer != null) {
            if (currentGameSession != null) {
                currentGameSession.handleDisconnect(userId);
                sendTableUpdateToParticipants("DISCONNECT", currentGameSession.getCommunityCards());
            }
            gamePlayer.setDisconnected(true);
        }
        return Uni.createFrom().voidItem();
    }

    public Uni<Void> leaveSeat(Integer userId, WebsocketSession session) {
        GamePlayer gamePlayer = seats.values().stream()
                .filter(p -> p != null && p.getUser().getUserId() == userId)
                .findFirst()
                .orElse(null);

        if (gamePlayer == null) return Uni.createFrom().voidItem();

        LOG.infov("Player {0} left seat {1} at table {2}",
                gamePlayer.getUser().getUsername(),
                gamePlayer.getSeatId(),
                tableName
        );

        int stackAmount = gamePlayer.getStack();
        seats.remove(gamePlayer.getSeatId());

        return userService.unlockBalance(userId, stackAmount)
                .flatMap(unused -> {
                    if (currentGameSession != null) {
                        currentGameSession.handleLeave(userId);
                    }

                    sendTableUpdateToParticipants("LEAVE_SEAT", 
                            currentGameSession != null ? currentGameSession.getCommunityCards() : List.of());

                    return userService.fetchUserBalance(userId)
                            .onItem().invoke(balance -> gameService.notifyBalanceUpdate(userId, balance))
                            .replaceWithVoid();
                });
    }

    public void startGame() {
        if (currentGameSession != null) {
            return;
        }

        long activePlayers = seats.values().stream()
                .filter(Objects::nonNull)
                .filter(player -> player.getStack() > 0 && !player.isSittingOut())
                .count();

        if (activePlayers < 2) {
            LOG.infov("Not enough players to start the game at table {0}. Waiting for more players...", tableName);
            sendGameStateUpdateToParticipants(GameSession.State.WAITING_FOR_PLAYERS, List.of());
            return; 
        }

        for (GamePlayer gamePlayer : seats.values()) {
            if (gamePlayer != null) {
                gamePlayer.resetStateForNewGame();
            }
        }

        int playablePlayers = (int) activePlayers;
        currentDealer = (currentDealer + 1) % playablePlayers;

            String clientSeed = UUID.randomUUID().toString(); 
            currentGameSession = new GameSession(
                UUID.randomUUID().toString(), 
                this,                        
                currentDealer,                
                seats,                        
                userService,                 
                clientSeed,
                this.gameService                 
            );
        currentGameSession.startGame();
        LOG.infov("Game started at table {0} with {1} active players", tableName, activePlayers);
    }

    public void startNextGame(boolean isFolded) {
        if (currentGameSession != null) {
            gameService.createGameSessionSnapshot(
                            currentGameSession.getSessionId(),
                            Math.toIntExact(tableId),
                            currentGameSession.createSessionDetails())
                    .subscribe().with(
                            unused -> LOG.infov("Game session snapshot created for table {0}", tableName),
                            throwable -> LOG.errorv(throwable, "Error creating game session snapshot for table {0}", tableName));
        }

        this.currentGameSession = null;

        for (GamePlayer player : seats.values()) {
            if (player == null) continue;

            if (player.getStack() <= 0) {
                if (player.isBot() && player.getBotRecharges() < 4) {
                    int amount = this.maxBuyIn; 
                    player.incrementBotRecharges();
                    notifyPlayerRecharge(player.getUser().getUserId(), amount);
                    continue;
                }
                if (player.getNoBalanceStartDate() == null) {
                    player.setNoBalanceStartDate(LocalDateTime.now());
                }
            } else {
                player.setNoBalanceStartDate(null);
                if (player.isSittingOut()) {
                    player.setSittingOut(false);
                    player.setInHand(true);
                    LOG.infov("Player {0} back in-hand at table {1}", 
                            player.getUser().getUsername(), tableName);
                }
            }

            if (!player.isBot() && player.getTimeoutCount() >= 3 && !player.isSittingOut()) {
                LOG.infov("Player {0} is sitting out due to timeout at table {1}",
                        player.getUser().getUsername(), tableName);
                player.setSittingOut(true);
            }
        }

        startGame();
    }

    public Uni<Void> kickPlayerForce(Integer userId) {
        LOG.infov("Trying to kick player {0} from table {1}", userId, tableId);

        GamePlayer player = seats.values().stream()
                .filter(p -> p != null && p.getUser().getUserId() == userId)
                .findFirst()
                .orElse(null);

        if (player != null) {
            kickPlayerForce(player);
        }

        return Uni.createFrom().voidItem();
    }

    private void kickPlayerForce(GamePlayer gamePlayer) {
        if (gamePlayer == null || gamePlayer.getUser() == null) return;

        LOG.infov("Kicking player {0} from table {1}", gamePlayer.getUser().getUsername(), tableName);

        if (currentGameSession != null && currentGameSession.getOriginalPlayerList().contains(gamePlayer)) {
            LOG.infov("Player {0} was in a running game. Auto-folding.", gamePlayer.getUser().getUsername());

            currentGameSession.receivePlayerAction(
                gamePlayer.getUser().getUserId(), 
                ActionType.FOLD, 
                0, 
                true
            );
        }

        gamePlayer.setSittingOut(true);

        leaveSeat(gamePlayer.getUser().getUserId(), null)
            .subscribe().with(
                unused -> LOG.infov("Player {0} successfully removed from table {1}", 
                                    gamePlayer.getUser().getUsername(), tableName),
                failure -> LOG.errorv("Failed to remove player {0} from table {1}: {2}", 
                                    gamePlayer.getUser().getUsername(), tableName, failure.getMessage())
            );

        sendTableUpdateToParticipants(
            "KICK_PLAYERS",
            currentGameSession != null ? currentGameSession.getCommunityCards() : List.of()
        );

        LOG.infov("Player {0} set to sit out and folded at table {1}", 
                gamePlayer.getUser().getUsername(), tableName);
    }

    public void receivePlayerAction(Integer playerId, GameSession.ActionType actionType, int amount) {
        if (currentGameSession == null) {
            throw new IllegalStateException("No game in progress");
        }
        currentGameSession.receivePlayerAction(playerId, actionType, amount, false);
    }

    public void notifyBalanceUpdate(Integer userId, UserBalance userBalance) {
        for (WebsocketSession playerSession : involvedSessions.values()) {
            if (playerSession.getUser() != null && playerSession.getUser().getUserId() == userId) {
                gameService.sendWebsocketEvent(new WebsocketEvent(
                    playerSession.getId(),
                    "BALANCE_UPDATE",
                    new JsonObject()
                        .put("userId", userId)
                        .put("balance", userBalance.getBalance())
                        .put("lockedAmount", userBalance.getLockedAmount())
                ));
            }
        }
    }
    
    public void markZeroStackPlayersAtHandEnd() {
        LocalDateTime now = LocalDateTime.now();
        for (GamePlayer player : seats.values()) {
            if (player != null && player.getStack() <= 0 && player.getZeroStackStartDate() == null) {
                player.setZeroStackStartDate(now);
                LOG.infov("Player {0} has 0 stack at table {1}, will be kicked in 10 sec",
                        player.getUser().getUsername(), tableName);
            }
        }
    }

    public void handleAutoActions() {
        LocalDateTime now = LocalDateTime.now();

        for (GamePlayer player : seats.values()) {
            if (player == null) continue;

            if (player.getZeroStackStartDate() != null && player.getStack() > 0) {
                player.setZeroStackStartDate(null);
            }

            if (player.getZeroStackStartDate() != null &&
                player.getZeroStackStartDate().plusSeconds(60).isBefore(now)) {
                kickPlayerForce(player);
                continue;
            }

            if (currentGameSession != null && currentGameSession.getCurrentPlayer() == player) {
                currentGameSession.checkForTurnTimeouts();
            }

            if (player.isDisconnected() &&
                player.getDisconnectedAt() != null &&
                player.getSitOutStartDate() == null) {
                player.setSittingOut(true);
            }

            if (player.isSittingOut() &&
                player.getSitOutStartDate() != null &&
                player.getSitOutStartDate().plusSeconds(60).isBefore(now)) {
                kickPlayerForce(player);
            }
        }
    }

    public void sendGameStateUpdateToParticipants(GameSession.State state, List<GameCard> communityCards) {
        for (WebsocketSession playerSession : involvedSessions.values()) {
            List<GameCard> correctedCommunityCards = new ArrayList<>();

            if (currentGameSession != null) {
                switch (currentGameSession.getState()) {
                    case PRE_FLOP:
                        correctedCommunityCards = new ArrayList<>();
                        break;
                    case FLOP:
                        correctedCommunityCards.addAll(currentGameSession.getCommunityCards().subList(0, 3));
                        break;
                    case TURN:
                        correctedCommunityCards.addAll(currentGameSession.getCommunityCards().subList(0, 4));
                        break;
                    case RIVER:
                    case SHOWDOWN:
                    case FINISHED:
                        correctedCommunityCards.addAll(currentGameSession.getCommunityCards());
                        break;
                    case WAITING_FOR_PLAYERS:
                        correctedCommunityCards = new ArrayList<>();
                        break;
                    default:
                        throw new IllegalStateException("Unexpected value: " + currentGameSession.getState());
                }
            }

            List<JsonObject> serializedPlayers = new ArrayList<>();
            if (currentGameSession != null) {
                for (GamePlayer player : currentGameSession.getOriginalPlayerList()) {
                    serializedPlayers.add(serializePlayer(player));
                }
            }

            gameService.sendWebsocketEvent(new WebsocketEvent(
                playerSession.getId(),
                "GAME",
                new JsonObject()
                    .put("action", "GAME_STATE_UPDATE")
                    .put("state", state.name())
                    .put("currentPot", currentGameSession != null ? currentGameSession.getPot() : 0)
                    .put("playerBets", currentGameSession != null ? currentGameSession.getPlayerBets() : new HashMap<>())
                    .put("pots", currentGameSession != null ? currentGameSession.getSidePots() : new ArrayList<>())
                    .put("communityCards", correctedCommunityCards)
                    .put("players", serializedPlayers)
            ));
        }
    }

    private JsonObject serializePlayer(GamePlayer player) {
        JsonObject json = new JsonObject();

        json.put("seatId", player.getSeatId());
        json.put("stack", player.getStack());
        json.put("winnings", player.getWinnings());
        json.put("inHand", player.isInHand());
        json.put("isFolded", player.isFolded());
        json.put("isAllIn", player.isAllIn());
        json.put("isWinner", player.isWinner());
     

        if (player.getHoleCards() != null) {
            json.put("holeCards", player.getHoleCards().stream()
                .map(this::serializeCard)
                .toList());
        } else {
            json.put("holeCards", new ArrayList<>());
        }

        if (player.getHand() != null) {
            json.put("inHand", serializeHand(player.getHand()));
        } else {
            json.put("inHand", null);
        }
        return json;
    }

    private JsonObject serializeCard(GameCard card) {
        return new JsonObject()
            .put("suit", card.getSuit().name())
            .put("rank", card.getRank().name())
            .put("secret", card.isSecret());
    }

    private JsonObject serializeHand(GameHand hand) {
        JsonObject json = new JsonObject();
        json.put("rank", hand.getRank().name());

        if (hand.getRankCards() != null) {
            json.put("rankCards", hand.getRankCards().stream()
                .map(this::serializeCard)
                .toList());
        } else {
            json.put("rankCards", new ArrayList<>());
        }

        return json;
    }

    public void sendTurnUpdateToParticipants(GamePlayer gamePlayer, boolean isAuto) {
        if (currentGameSession == null) {
            throw new IllegalStateException("No game in progress");
        }

        LocalDateTime turnStart = gamePlayer.getTurnStartDate(); 
        int turnDurationSeconds = TIMEOUT_SECONDS; 

        for (WebsocketSession playerSession : involvedSessions.values()) {
            gameService.sendWebsocketEvent(new WebsocketEvent(
                    playerSession.getId(),
                    "GAME",
                    new JsonObject()
                            .put("action", "TURN_UPDATE")
                            .put("currentPlayerSeat", gamePlayer.getSeatId())
                            .put("isAuto", isAuto)
                            .put("turnStartTime", turnStart != null ? turnStart.toString() : null)
                            .put("turnDuration", turnDurationSeconds)
            ));
        }
    }

    public void propagateCombinedPotUpdate(Map<Integer, GameHand> hands, List<GameSidePot> pots) {
        if (currentGameSession == null) {
            throw new IllegalStateException("No game in progress");
        }

        JsonArray sidePotsJson = new JsonArray(
            pots.stream().map(GameSidePot::toJson).toList()
        );


        Map<Integer, Integer> playerStacks = new HashMap<>();
        for (Map.Entry<Integer, GamePlayer> entry : seats.entrySet()) {
            if (entry.getValue() != null) {
                playerStacks.put(entry.getKey(), entry.getValue().getStack());
            }
        }

        JsonObject handsJson = new JsonObject();
        for (GamePlayer player : currentGameSession.getOriginalPlayerList()) {
            if (player.isWinner()) {
                handsJson.put(String.valueOf(player.getSeatId()), new JsonObject()
                    .put("seatId", player.getSeatId())
                    .put("user", JsonObject.mapFrom(player.getUser()))
                    .put("holeCards", GameCard.toJsonArray(player.getHoleCards(), false))
                    .put("bestHandCards", GameCard.toJsonArray(player.getBestHandCards(), false)) 
                    .put("winnings", player.getWinnings())
                    .put("netResult", player.getNetResult())
                    .put("isWinner", player.isWinner())
                );
            }
        }

        JsonArray communityCardsJson = GameCard.toJsonArray(currentGameSession.getCommunityCards(), false);


        for (WebsocketSession session : involvedSessions.values()) {
            gameService.sendWebsocketEvent(new WebsocketEvent(
                session.getId(),
                "GAME",
                new JsonObject()
                    .put("action", "COMBINED_SPLIT_POT")
                    .put("stacks", playerStacks)
                    .put("hands", handsJson)
                    .put("sidePots", sidePotsJson)
                    .put("communityCards", communityCardsJson)
            ));
        }
    }

    public void propagatePlayerEvent(GamePlayer currentPlayer, GameSession.ActionType actionType, int amount, int updatedStack, Map<Integer, Integer> playerBets ) {
        if (currentGameSession == null) {
            throw new IllegalStateException("No game in progress");
        }
        if (currentPlayer != null) {
            for (WebsocketSession playerSession : involvedSessions.values()) {
                List<GameCard> cards = new ArrayList<>();
                if (GameSession.ActionType.REVEAL_CARDS.equals(actionType)) {
                    cards = currentPlayer.getHoleCards();
                }
                gameService.sendWebsocketEvent(new WebsocketEvent(
                        playerSession.getId(),
                        "GAME",
                        new JsonObject()
                                .put("action", "PLAYER_ACTION")
                                .put("seatId", currentPlayer.getSeatId())
                                .put("actionType", actionType.name())
                                .put("amount", amount)
                                .put("updatedStack", updatedStack)
                                .put("currentBets", playerBets)
                                .put("currentPot", currentGameSession.getPot())
                                .put("cards", cards)

                ));
            }
        }
    }

    public void sendPersonalHoleCardsToPlayers() {
        if (currentGameSession == null) {
            throw new IllegalStateException("No game in progress");
        }
        Set<Integer> playerUserIds = new HashSet<>();
        Map<Integer, List<GameCard>> hiddenHoleCards = new HashMap<>();
        Map<Integer, Map<Integer, List<GameCard>>> personalizedHoleCards = new HashMap<>();

        int holeCardCount = getHoleCardCountForVariant();

        for (Map.Entry<Integer, GamePlayer> entry : seats.entrySet()) {
            GamePlayer gamePlayer = entry.getValue();
            if (gamePlayer != null && gamePlayer.isInHand() && !gamePlayer.isSittingOut() && !gamePlayer.getHoleCards().isEmpty()) {
                List<GameCard> hiddenCards = new ArrayList<>();
                for (int i = 0; i < holeCardCount; i++) {
                    hiddenCards.add(new GameCard(true)); 
                }
                hiddenHoleCards.put(entry.getKey(), hiddenCards);
            }
        }

        for (Map.Entry<Integer, GamePlayer> entry : seats.entrySet()) {
            GamePlayer gamePlayer = entry.getValue();
            if (gamePlayer != null) {
                Map<Integer, List<GameCard>> personalCards = new HashMap<>(hiddenHoleCards);
                if (gamePlayer.isInHand() || !gamePlayer.isSittingOut()) {
                    personalCards.put(entry.getKey(), gamePlayer.getHoleCards());
                }
                if (User.Role.ADMIN.equals(gamePlayer.getUser().getRole())) {
                    for (Map.Entry<Integer, GamePlayer> seatEntry : seats.entrySet()) {
                        GamePlayer seatPlayer = seatEntry.getValue();
                        if (seatPlayer != null && seatPlayer.isInHand()) {
                            personalCards.put(seatEntry.getKey(), seatPlayer.getHoleCards());
                        }
                    }
                }
                personalizedHoleCards.put(gamePlayer.getUser().getUserId(), personalCards);
                playerUserIds.add(gamePlayer.getUser().getUserId());
            }
        }

        for (WebsocketSession socketSession : involvedSessions.values()) {
            if (socketSession.getUser() != null && playerUserIds.contains(socketSession.getUser().getUserId())) {
                gameService.sendWebsocketEvent(new WebsocketEvent(
                        socketSession.getId(),
                        "GAME",
                        new JsonObject()
                                .put("action", "HOLE_CARDS")
                                .put("holeCards", personalizedHoleCards.get(socketSession.getUser().getUserId()))
                ));
            } else {
                gameService.sendWebsocketEvent(new WebsocketEvent(
                        socketSession.getId(),
                        "GAME",
                        new JsonObject()
                                .put("action", "HOLE_CARDS")
                                .put("holeCards", hiddenHoleCards)
                ));
            }
        }
    }

    private int getHoleCardCountForVariant() {
        String variant = getGameVariant();
        return variant.equals(GameVariant.OMAHA.name()) ? 4 : 2; 
    }

    private int getLockedAmountForPlayer(GamePlayer gamePlayer) {
        if (gamePlayer != null) {
            return gamePlayer.getStack(); 
        }
        return 0; 
    }   

    public void sendTableUpdateToParticipants(String action, List<GameCard> communityCards) {
        for (WebsocketSession involvedSession : involvedSessions.values()) {
            GamePlayer thisPlayer = seats.values().stream()
                    .filter(Objects::nonNull)
                    .filter(seat -> seat.getUser().getUserId() == involvedSession.getUser().getUserId())
                    .findFirst().orElse(null);

            int lockedAmount = getLockedAmountForPlayer(thisPlayer);

            gameService.sendWebsocketEvent(new WebsocketEvent(
                    involvedSession.getId(),
                    "TABLE",
                    new JsonObject()
                            .put("action", action)
                            .put("tableId", tableId)
                            .put("table", this)
                            .put("session", createSessionData(thisPlayer, communityCards))
                            .put("lockedAmount", lockedAmount)  
                            .put("playersInTable", getPlayersInTable())
                            .put("activePlayers", getActivePlayers())
            ));
        }
    }


    /**
     * ⚡ OPTIMIZED: Sends a single combined message with both table state and player action.
     * Replaces separate sendTableUpdateToParticipants + propagatePlayerEvent calls.
     * Reduces network messages from 2 to 1 per action = 50% reduction in traffic.
     */
    public void sendPlayerActionUpdate(
        GamePlayer currentPlayer, 
        GameSession.ActionType actionType, 
        int amount,
        boolean isTimeoutActed,
        List<GameCard> communityCards,
        Map<Integer, Integer> playerBets
    ) {
        long startTime = System.nanoTime();
        LOG.infov("📤 [SENDING RESPONSE] action=%s, player=%s, timestamp=%s",
                actionType, currentPlayer.getUser().getUsername(), java.time.LocalDateTime.now());
        
        if (currentGameSession == null) {
            throw new IllegalStateException("No game in progress");
        }

        // Build action data once
        JsonObject actionData = new JsonObject()
            .put("action", "PLAYER_ACTION")
            .put("seatId", currentPlayer.getSeatId())
            .put("actionType", actionType.name())
            .put("amount", amount)
            .put("updatedStack", currentPlayer.getStack())
            .put("currentBets", playerBets)
            .put("currentPot", currentGameSession.getPot())
            .put("isTimeout", isTimeoutActed);

        // Add revealed cards if needed
        if (GameSession.ActionType.REVEAL_CARDS.equals(actionType)) {
            actionData.put("cards", currentPlayer.getHoleCards());
        }

        // ⚡ OPTIMIZATION: Cache session data for each player (avoid recreating 8 times)
        Map<Integer, JsonObject> cachedSessionData = new ConcurrentHashMap<>();
        
        // Pre-calculate common data
        int playersInTable = getPlayersInTable();
        int activePlayers = getActivePlayers();

        // ⚡ MEGA OPTIMIZATION: Parallel message sending (200ms faster!)
        List<CompletableFuture<Void>> sendTasks = involvedSessions.values().stream()
            .map(playerSession -> CompletableFuture.runAsync(() -> {
                GamePlayer thisPlayer = seats.values().stream()
                    .filter(Objects::nonNull)
                    .filter(seat -> seat.getUser().getUserId() == playerSession.getUser().getUserId())
                    .findFirst().orElse(null);

                // ⚡ FIX: Send to spectators too (thisPlayer can be null for spectators)
                JsonObject sessionData;
                int lockedAmount = 0;
                
                if (thisPlayer != null) {
                    // Player has a seat - use personalized session data
                    sessionData = cachedSessionData.computeIfAbsent(
                        thisPlayer.getSeatId(),
                        seatId -> createSessionData(thisPlayer, communityCards)
                    );
                    lockedAmount = getLockedAmountForPlayer(thisPlayer);
                } else {
                    // Spectator - use generic session data (no hole cards)
                    sessionData = cachedSessionData.computeIfAbsent(
                        -1,  // Use -1 as key for spectator data
                        seatId -> createSessionData(null, communityCards)
                    );
                }

                // ⚡ SINGLE COMBINED MESSAGE
                gameService.sendWebsocketEvent(new WebsocketEvent(
                    playerSession.getId(),
                    "GAME",
                    new JsonObject()
                        .put("action", "PLAYER_ACTION_WITH_STATE")
                        .put("playerAction", actionData)
                        .put("tableUpdate", new JsonObject()
                            .put("action", isTimeoutActed ? "TIMEOUT" : "NO_TIMEOUT")
                            .put("tableId", tableId)
                            .put("table", this)
                            .put("session", sessionData)
                            .put("lockedAmount", lockedAmount)
                            .put("playersInTable", playersInTable)
                            .put("activePlayers", activePlayers)
                        )
                ));
            }))
            .collect(Collectors.toList());

        // Wait for all messages to be sent (max 50ms in parallel)
        CompletableFuture.allOf(sendTasks.toArray(new CompletableFuture[0])).join();
        
        long duration = (System.nanoTime() - startTime) / 1_000_000;
        LOG.infov("✅ [RESPONSE SENT] action=%s, sendTime=%dms", actionType, duration);
    }
    
    public void sendChatToParticipants(String username, String content) {
        for (WebsocketSession session : involvedSessions.values()) {
            gameService.sendWebsocketEvent(new WebsocketEvent(
                    session.getId(),
                    "CHAT",
                    new JsonObject()
                            .put("username", username)
                            .put("content", content)
            ));
        }
    }

      /*
     * Getters and Setters
     */
    public Long getTableId() {
        return tableId;
    }

    public void setTableId(Long tableId) {
        this.tableId = tableId;
    }

     public String getSecureTableId() {
        if (tableId == null) return null;
        return Base64.getUrlEncoder().encodeToString(tableId.toString().getBytes());
    }

    public String getTableName() {
        return tableName;
    }

    public void setTableName(String tableName) {
        this.tableName = tableName;
    }

    public Integer getMaxPlayers() {
        return maxPlayers;
    }

    public void setMaxPlayers(Integer maxPlayers) {
        this.maxPlayers = maxPlayers;
    }

    public Integer getBigBlind() {
        return bigBlind;
    }

    public void setBigBlind(Integer bigBlind) {
        this.bigBlind = bigBlind;
    }

    public Integer getSmallBlind() {
        return smallBlind;
    }

    public void setSmallBlind(Integer smallBlind) {
        this.smallBlind = smallBlind;
    }

    public Integer getMinBuyIn() {
        return minBuyIn;
    }

    public void setMinBuyIn(Integer minBuyIn) {
        this.minBuyIn = minBuyIn;
    }

    public Integer getMaxBuyIn() {
        return maxBuyIn;
    }

    public void setMaxBuyIn(Integer maxBuyIn) {
        this.maxBuyIn = maxBuyIn;
    }

    public Map<Integer, GamePlayer> getSeats() {
        return seats;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public Integer getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(Integer createdBy) {
        this.createdBy = createdBy;
    }

    public Map<String, WebsocketSession> getInvolvedSessions() {
        return involvedSessions;
    }

    public Integer getCurrentDealer() {
        return currentDealer;
    }

    public enum TableAction {
        SUBSCRIBE,
        TAKE_SEAT,
        LEAVE_SEAT,
        RECHARGE,
        RECONNECT
    }

    public void setGameVariant(String variant) {
        if (variant == null || !isValidVariant(variant)) {
            this.variant = GameVariant.TEXAS.name();  
        } else {
            this.variant = variant.toUpperCase(); 
        }
    }

    private boolean isValidVariant(String variant) {
        try {
            GameVariant.valueOf(variant.toUpperCase());
            return true;
        } catch (IllegalArgumentException e) {
            return false;  
        }
    }

    public String getGameVariant() {
        return variant;
    }
 

/* ----------------------------getter setter-------------------------------------------------- */
    public String getSecureId() {
        return secureId;
    }

    public void setSecureId(String secureId) {
        this.secureId = secureId;
    }
    
    public double getRakePercent() {
        return rakePercent;
    }

    public void setRakePercent(double rakePercent) {
        this.rakePercent = rakePercent;
    }

    public int getTotalRakeCollected() {
        return totalRakeCollected;
    }

    public void addRakeCollected(int rake) {
        this.totalRakeCollected += rake;
    }
    public int getPlayersInTable() {
        return (int) seats.values().stream()
                     .filter(Objects::nonNull)
                     .count();
    }

    public int getActivePlayers() {
        return (int) seats.values().stream()
                .filter(Objects::nonNull)
                .filter(p -> !p.isSittingOut())
                .filter(p -> !p.isDisconnected())
                .filter(p -> p.getStack() > 0)
                .count();
    }

    public int getSmallBlindSeatId() {
        int max = maxPlayers;
        int seat = currentDealer;

        for (int i = 1; i <= max; i++) {
            int next = (seat + i) % max;
            GamePlayer p = seats.get(next);
            if (p != null && p.getStack() > 0 && !p.isSittingOut()) {
                return next;
            }
        }
        return -1;
    }

    public void loadFromRecord(PokerTableRecord r) {
        this.tableId = r.getTableId();
        this.tableName = r.getTableName();
        this.maxPlayers = r.getMaxPlayers();
        this.bigBlind = r.getBigBlind();
        this.smallBlind = r.getSmallBlind();
        this.minBuyIn = r.getMinBuyIn();
        this.maxBuyIn = r.getMaxBuyIn();
        this.rakePercent = r.getRakePercent().doubleValue(); 
        this.createdAt = r.getCreatedAt();
        this.createdBy = r.getCreatedBy();
        this.secureId = r.getSecureId();
        this.variant = r.getVariant().toUpperCase();
    }

}
