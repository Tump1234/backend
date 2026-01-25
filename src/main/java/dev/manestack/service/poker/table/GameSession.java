package dev.manestack.service.poker.table;

import dev.manestack.endpoint.ws.GlobalSocket;
import dev.manestack.service.GameService;
import dev.manestack.service.UserService;
import dev.manestack.service.poker.card.FairGameDeck;
import dev.manestack.service.poker.card.GameCard;
import dev.manestack.service.poker.card.GameHand;
import dev.manestack.service.poker.card.GameHandEvaluator;
import dev.manestack.service.poker.card.GameHandRank;
import dev.manestack.service.poker.card.GameVariant;
import io.smallrye.mutiny.tuples.Tuple3;
import io.vertx.core.json.JsonObject;
import jakarta.inject.Inject;

import org.jboss.logging.Logger;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jooq.DSLContext;


public class GameSession {
    private static final Logger LOG = Logger.getLogger(GameSession.class);
    private static final Integer TIMEOUT_SECONDS = 30;
    public static final Integer ALL_IN_REVEAL_DELAY_MILLIS = 1500;
    private static final BigDecimal JACKPOT_RATE = BigDecimal.valueOf(0.01);
    private final String sessionId;
    private final GameTable table;
    private final List<GamePlayer> originalPlayerList = new ArrayList<>();
    // private final GameDeck deck;
    private State state;
    private GamePlayer currentPlayer;
    private int pot;
    private int pivotalPlayerIndex;
    private boolean isAllInFlip = false;
    private double totalRake;
    private int lastRaiseSeat = -1;
    private int lastAggressorSeat = -1; 
    private int bigBlindSeatIndex;
    private int smallBlindSeatIndex;
    private int dealerSeatIndex = 0;
    private final Random RANDOM = new Random();
    private final List<GameCard> communityCards = new ArrayList<>();
    private final List<GameCard> destinedCommunityCardList = new ArrayList<>();
    private final Queue<GameCard> destinedCommunityCards = new LinkedList<>();
    private final Queue<GamePlayer> currentQueue = new LinkedList<>();
    private final Queue<GamePlayer> actedQueue = new LinkedList<>();
    private final Map<Integer, Integer> playerBets = new HashMap<>();
    private final Map<Integer, GameHand> revealedHands = new HashMap<>();
    private final List<GameSidePot> sidePots = new ArrayList<>();
    private final Map<Integer, Tuple3<Double, Double, Double>> monteCarloValues = new HashMap<>();
    private final Queue<GamePlayer> showdownQueue = new LinkedList<>();
    private final ScheduledExecutorService showdownScheduler = Executors.newSingleThreadScheduledExecutor();
    private boolean winningsCalculated = false;
    private boolean showdownStarted = false;
    private final List<Runnable> onFinishCallbacks = new ArrayList<>();
    private Map<Integer, GamePlayer> seats = new HashMap<>(); 
    private final FairGameDeck deck;      
    private final String clientSeed;      
    private final String serverSeed;        
    private final String deckHash;  
    private final GameService gameService;
    private volatile Integer currentActingSeat; 
    private static final double LOSS_BONUS_RATE = 0.10;


    @Inject
    UserService userService;
    @Inject
    DSLContext jooq;


   public GameSession(
            String sessionId,
            GameTable table,
            int dealerPosition,
            Map<Integer, GamePlayer> players,
            UserService userService,
            String clientSeed, 
            GameService gameService 
    ) {
        this.sessionId = sessionId;
        this.table = table;
        this.state = State.WAITING_FOR_PLAYERS;
        this.userService = userService;
        this.gameService = gameService;

        this.clientSeed = clientSeed != null ? clientSeed : UUID.randomUUID().toString();
        this.deck = new FairGameDeck(this.clientSeed);
        this.deckHash = deck.getDeckHash();
        this.serverSeed = deck.getServerSeed();

        for (int i = 0; i < 5; i++) {
            GameCard gameCard = deck.drawCard();
            destinedCommunityCardList.add(gameCard);
            destinedCommunityCards.add(gameCard);
        }

        this.pivotalPlayerIndex = dealerPosition;

        List<Integer> orderedSeats = players.keySet().stream().sorted().toList();
        for (int seat : orderedSeats) {
            GamePlayer player = players.get(seat);
            if (player != null && player.getStack() > 0 && !player.isSittingOut()) {
                originalPlayerList.add(player);
            }
        }
    }


    public String getDeckHash() { return deckHash; }
    public String getServerSeed() { return serverSeed; }
    public String getClientSeed() { return clientSeed; }
    
    public static class BlindsInfo {
        public final int smallBlindSeat;
        public final int bigBlindSeat;

        public BlindsInfo(int sb, int bb) {
            this.smallBlindSeat = sb;
            this.bigBlindSeat = bb;
        }
    }

    private GamePlayer getNextActivePlayer(int startIndex) {
        int totalPlayers = originalPlayerList.size();
        for (int i = 1; i <= totalPlayers; i++) {
            int index = (startIndex + i) % totalPlayers;
            GamePlayer player = originalPlayerList.get(index);
            if (player != null && player.isInHand()) {
                return player;
            }
        }
        return null; 
    }

    private BlindsInfo assignAndPostBlinds() {
        int smallBlindAmount = table.getSmallBlind();
        int bigBlindAmount = table.getBigBlind();

        // --- Dealer ---
        GamePlayer dealerPlayer = originalPlayerList.get(pivotalPlayerIndex);
        if (dealerPlayer == null) return null;
        dealerSeatIndex = dealerPlayer.getSeatId();

        // --- Small Blind ---
        GamePlayer smallBlindPlayer = getNextActivePlayer(pivotalPlayerIndex);
        if (smallBlindPlayer == null) return null;

        int sbDeduct = Math.min(smallBlindAmount, smallBlindPlayer.getStack());
        smallBlindPlayer.deductFromStack(sbDeduct);
        smallBlindPlayer.addToTotalContribution(sbDeduct);
        if (smallBlindPlayer.getStack() == 0) {
            smallBlindPlayer.setAllIn(true);
            currentQueue.remove(smallBlindPlayer);

        }        
        smallBlindSeatIndex = smallBlindPlayer.getSeatId();

        // Heads-up special case: dealer posts SB
        if (originalPlayerList.size() == 2) {
            dealerSeatIndex = smallBlindPlayer.getSeatId();
        }

        actedQueue.add(smallBlindPlayer);
        playerBets.put(smallBlindPlayer.getSeatId(), sbDeduct);
        table.propagatePlayerEvent(smallBlindPlayer,
                smallBlindPlayer.isAllIn() ? ActionType.ALL_IN : ActionType.SMALL_BLIND,
                sbDeduct, smallBlindPlayer.getStack(), playerBets);

        lastRaiseSeat = smallBlindPlayer.getSeatId();

        // --- Big Blind ---
        GamePlayer bigBlindPlayer = getNextActivePlayer(originalPlayerList.indexOf(smallBlindPlayer));
        if (bigBlindPlayer == null) return null;

        int bbDeduct = Math.min(bigBlindAmount, bigBlindPlayer.getStack());
        bigBlindPlayer.deductFromStack(bbDeduct);
        bigBlindPlayer.addToTotalContribution(bbDeduct);
        if (bigBlindPlayer.getStack() == 0) {
            bigBlindPlayer.setAllIn(true);
            currentQueue.remove(bigBlindPlayer);

        }
        bigBlindSeatIndex = bigBlindPlayer.getSeatId();
        playerBets.put(bigBlindPlayer.getSeatId(), bbDeduct);

        actedQueue.add(bigBlindPlayer);
        table.propagatePlayerEvent(bigBlindPlayer,
                bigBlindPlayer.isAllIn() ? ActionType.ALL_IN : ActionType.BIG_BLIND,
                bbDeduct, bigBlindPlayer.getStack(), playerBets);

        LOG.infov("Blinds assigned - Dealer: {0}, SB: {1}, BB: {2}",
                dealerSeatIndex, smallBlindPlayer.getSeatId(), bigBlindPlayer.getSeatId());

        // --- Rotate action queue starting after BB ---
        rotateQueue(bigBlindSeatIndex);

        return new BlindsInfo(smallBlindSeatIndex, bigBlindSeatIndex);
    }

    public void startGame() {
        for (GamePlayer gamePlayer : originalPlayerList) {
            gamePlayer.resetStateForNewGame();
        }

        state = State.PRE_FLOP;
        assignAndPostBlinds();
        dealCards();
        table.sendGameStateUpdateToParticipants(state, communityCards);
        table.sendTableUpdateToParticipants("NO_TIMEOUT", communityCards);
        promptNextPlayer();
    }

    private void rotateQueue(int startAfterSeat) {
        currentQueue.clear();

        // Collect all active players sorted by seat ID
        List<GamePlayer> activePlayers = originalPlayerList.stream()
                .filter(p -> p != null && p.isInHand() && !p.isAllIn() && !p.isSittingOut())
                .sorted(Comparator.comparingInt(GamePlayer::getSeatId))
                .toList();

        if (activePlayers.isEmpty()) {
            LOG.infov("No active players found to start betting in session {0}", sessionId);
            return;
        }

        // Find the first player whose seat is greater than startAfterSeat
        int rotateIndex = 0;
        for (int i = 0; i < activePlayers.size(); i++) {
            if (activePlayers.get(i).getSeatId() > startAfterSeat) {
                rotateIndex = i;
                break;
            }
        }

        // Rotate the list starting from rotateIndex
        for (int i = 0; i < activePlayers.size(); i++) {
            int index = (rotateIndex + i) % activePlayers.size();
            currentQueue.add(activePlayers.get(index));
        }

        LOG.infov("Rotated action queue starting after seat {0}: {1}",
        startAfterSeat,
        currentQueue.stream()
            .map(p -> p.getUser() != null
                ? p.getUser().getUsername() + "(" + p.getSeatId() + ")"
                : "empty")
            .toList()
    );

    }

    private void promptNextPlayer() {
        long nonAllInPlayersInHand = originalPlayerList.stream()
                .filter(p -> p.isInHand() && !p.isAllIn())
                .count();

        boolean allPlayersActed = currentQueue.isEmpty();

        LOG.infov("Non-all-in players remaining in hand: {0}", nonAllInPlayersInHand);

        // Check for heads-up scenario where BB is all-in for less than SB
        if (originalPlayerList.size() == 2 && state == State.PRE_FLOP) {
            int sbBet = playerBets.getOrDefault(smallBlindSeatIndex, 0);
            int bbBet = playerBets.getOrDefault(bigBlindSeatIndex, 0);
            GamePlayer bbPlayer = originalPlayerList.stream().filter(p -> p.getSeatId() == bigBlindSeatIndex).findFirst().orElse(null);
            
            if (bbPlayer != null && bbPlayer.isAllIn() && bbBet < sbBet) {
                LOG.infov("BB player is all-in for {0} which is less than SB bet of {1}. Going to showdown.", bbBet, sbBet);
                currentActingSeat = null;
                startShowdownRevealSequence();
                return;
            }
        }

        if (nonAllInPlayersInHand <= 1 && allPlayersActed) {
            LOG.infov("All active players are all-in. Starting showdown.");
            currentActingSeat = null;
            startShowdownRevealSequence();
            return;
        }

        if (currentQueue.isEmpty()) {

            boolean allBetsEqual = table.getSeats().values().stream()
                    .filter(p -> p.isInHand() && !p.isAllIn())
                    .map(p -> playerBets.getOrDefault(p.getSeatId(), 0))
                    .distinct()
                    .count() <= 1;

            boolean lastAggressorActive = table.getSeats().values().stream()
                    .anyMatch(p -> p.isInHand() && p.getSeatId() == lastAggressorSeat);

            if (allBetsEqual || !lastAggressorActive) {
                currentActingSeat = null;
                advanceGameState();
                return;
            } else {
                resetActedQueue();
            }
        }

        GamePlayer nextPlayer = null;

        while (!currentQueue.isEmpty()) {
            GamePlayer candidate = currentQueue.poll();

            if (candidate != null && candidate.isInHand() && !candidate.isAllIn()) {
                nextPlayer = candidate;
                break;
            }
        }

        if (nextPlayer == null) {
            LOG.warn("No valid player left in queue — advancing game state.");
            currentActingSeat = null;
            advanceGameState();
            return;
        }

        currentPlayer = nextPlayer;
        currentPlayer.setTurnStartDate(LocalDateTime.now());
        currentActingSeat = currentPlayer.getSeatId();

        table.sendTurnUpdateToParticipants(
                currentPlayer,
                !shouldAct()
        );

        if (currentPlayer.isBot()) {
            GamePlayer bot = currentPlayer;
            new Thread(() -> simulateGame(bot)).start();
        }

        LOG.infov(
                "Turn passed to player {0} at table {1} in session {2}",
                currentPlayer.getUser() != null ? currentPlayer.getUser().getUsername() : "Unknown",
                table.getTableName(),
                sessionId
        );
    }

    public void startShowdownRevealSequence() {
        if (showdownStarted) return;
        showdownStarted = true;

        LOG.infov("Starting showdown reveal sequence for session {0}", sessionId);

        List<GamePlayer> activePlayers = originalPlayerList.stream()
                .filter(GamePlayer::isInHand)
                .toList();

        // Case 1: Only one player left → instant winner
        if (activePlayers.size() == 1) {
            finishShowdownIfNeeded();
            return;
        }

        // Clear previous queue
        showdownQueue.clear();

        // Identify last aggressor (last player to bet or raise)
        GamePlayer lastAggressor = originalPlayerList.stream()
                .filter(p -> p.getSeatId() == lastRaiseSeat)
                .findFirst()
                .orElse(null);

            int totalPlayers = originalPlayerList.size();
            int lastAggressorIndex = originalPlayerList.indexOf(lastAggressor);

            for (int i = 1; i <= totalPlayers; i++) {
                int idx = (lastAggressorIndex + i) % totalPlayers;
                GamePlayer player = originalPlayerList.get(idx);
                if (player.isInHand()) {
                    showdownQueue.add(player);
                }
            }


        LOG.infov("Normal showdown. Last aggressor {0} reveals first.",
                lastAggressor != null ? lastAggressor.getUser().getUsername() : "none");

        revealNextShowdownPlayer();
    }

    private void revealNextShowdownPlayer() {
        if (showdownQueue.isEmpty()) {
            LOG.infov("All players' hole cards have been revealed for session {0}", sessionId);
            revealNextCommunityStageAllIn();
            return; 
        }

        GamePlayer player = showdownQueue.poll();
        if (player == null) {
            revealNextShowdownPlayer();
            return;
        }

        player.setRevealApproved(true);
        player.setTurnStartDate(LocalDateTime.now());
        table.sendTurnUpdateToParticipants(player, true);
        table.propagatePlayerEvent(player, ActionType.REVEAL_CARDS, 0, player.getStack(), playerBets);

        LOG.infov("Revealed player {0} cards during showdown.", player.getUser().getUsername());

        showdownScheduler.schedule(this::revealNextShowdownPlayer, 1, TimeUnit.SECONDS);
    }

    private void finishShowdownIfNeeded() {
        LOG.infov("All showdown players revealed. Calculating winners.");
        calculateWinningsAndRankHands();
        updateStacks();
        winningsCalculated = true;
        gameService.saveHandHistory(this)
            .subscribe().with(
                unused -> LOG.infov("Hand history saved for table {0}", table.getTableName()),
                failure -> LOG.errorv(failure, "Failed to save hand history for table {0}", table.getTableName())
            );
        state = State.FINISHED;
        handleFinishedState();
    }

    private void revealNextCommunityStageAllIn() {
        switch (state) {
            case PRE_FLOP -> {
                state = State.FLOP;
                communityCards.add(destinedCommunityCards.poll());
                communityCards.add(destinedCommunityCards.poll());
                communityCards.add(destinedCommunityCards.poll());
            }
            case FLOP -> {
                state = State.TURN;
                communityCards.add(destinedCommunityCards.poll());
            }
            case TURN -> {
                state = State.RIVER;
                communityCards.add(destinedCommunityCards.poll());
            }
            case RIVER -> {
                state = State.SHOWDOWN;
            }
            default -> {}
        }

        table.sendGameStateUpdateToParticipants(state, communityCards);

        if (state != State.SHOWDOWN) {
            showdownScheduler.schedule(this::revealNextCommunityStageAllIn, 2, TimeUnit.SECONDS);
        } else {
            showdownScheduler.schedule(this::finishShowdownIfNeeded, 0, TimeUnit.SECONDS);
        }
    }

    public void handleLeave(Integer userId) {
        LOG.infov("Player {0} left the game session {1}", userId, sessionId);
        GamePlayer leavingPlayer = originalPlayerList.stream()
                .filter(player -> player.getUser().getUserId() == userId)
                .findFirst()
                .orElse(null);
        if (leavingPlayer != null) {
            leavingPlayer.setInHand(false);
            if (currentPlayer != null && currentPlayer.getUser().getUserId() == userId) {
                promptNextPlayer();
            }
            if (originalPlayerList.stream().filter(GamePlayer::isInHand).count() <= 1) {
                LOG.infov("Only one player remaining in hand. Finishing game state early for session {0}", sessionId);
                state = State.SHOWDOWN;
                advanceGameState();
            }
        }
    }

    public void handleDisconnect(Integer userId) {
        LOG.infov("Player {0} disconnected from game session {1}", userId, sessionId);
        originalPlayerList.stream()
                .filter(player -> player.getUser().getUserId() == userId)
                .findFirst().ifPresent(disconnectedPlayer -> disconnectedPlayer.setDisconnected(true));
    }
    
    public void checkForTurnTimeouts() {
        if (State.FINISHED.equals(state)) {
            return;
        }
        if (currentPlayer != null && currentPlayer.isInHand() && !currentPlayer.isAllIn()) {
            LocalDateTime now = LocalDateTime.now();
            int checkSeconds = State.SHOWDOWN.equals(state) ? 5 : TIMEOUT_SECONDS;
            LocalDateTime turnExpiry = currentPlayer.getTurnStartDate() == null ? null : currentPlayer.getTurnStartDate().plusSeconds(checkSeconds);
            
            if (turnExpiry != null && now.isAfter(turnExpiry)) {
                LOG.infov("Player {0} has timed out in session {1}", currentPlayer.getUser().getUsername(), sessionId);
                try {
                    int maxBet = playerBets.values().stream().max(Integer::compareTo).orElse(0);
                    int playerBet = playerBets.getOrDefault(currentPlayer.getSeatId(), 0);
                    
                    if (currentPlayer.isSittingOut()) {
                        receivePlayerAction(currentPlayer.getUser().getUserId(), ActionType.FOLD, 0, true);
                    } else if (maxBet > playerBet) {
                        receivePlayerAction(currentPlayer.getUser().getUserId(), ActionType.FOLD, 0, true);
                    } else {
                        receivePlayerAction(currentPlayer.getUser().getUserId(), ActionType.CHECK, 0, true);
                    }
                } catch (Exception e) {
                    if (State.FINISHED.equals(state)) {
                        return;
                    }
                    LOG.errorv(e, "Error handling timeout for player {0} in session {1}", currentPlayer.getUser().getUsername(), sessionId);
                    receivePlayerAction(currentPlayer.getUser().getUserId(), ActionType.FOLD, 0, true);
                }
            }
        }
    }

    public void receivePlayerAction(Integer playerId, ActionType actionType, int amount, boolean isTimeoutActed) {
        long startTime = System.nanoTime();
        
        LOG.infov("📥 [ACTION START] player=%s, action=%s, amount=%d, timeout=%b, state=%s, timestamp=%s",
                currentPlayer != null ? currentPlayer.getUser().getUsername() : "unknown", 
                actionType, amount, isTimeoutActed, state, java.time.LocalDateTime.now());
        
        if (state == State.SHOWDOWN || state == State.FINISHED) {
            LOG.infov("Ignoring player action {0} during {1} state", actionType, state);
            return;
        }

        if (currentPlayer.isAllIn() || currentPlayer.getStack() <= 0) {
            LOG.infov("Ignoring action: player {0} is all-in or has 0 stack", currentPlayer.getUser().getUsername());
            promptNextPlayer();
            return;
        }

        LOG.infov(
            "Player {0} acted: {1} ({2}) at table {3}",
            currentPlayer.getUser().getUsername(),
            actionType,
            amount,
            table.getTableName()
        );

        // --- Process action ---
        switch (actionType) {

            case FOLD -> {
                currentPlayer.setFolded(true);
                currentPlayer.setInHand(false);
                playerBets.remove(currentPlayer.getSeatId());
            }

            case CHECK -> {
                int maxBet = playerBets.values().stream().max(Integer::compareTo).orElse(0);
                int currentBet = playerBets.getOrDefault(currentPlayer.getSeatId(), 0);
                if (maxBet > currentBet) {
                    LOG.infov("Invalid CHECK: player must call or fold.");
                    return;
                }
            }

            case CALL -> {
                int highestBet = playerBets.values().stream().max(Integer::compareTo).orElse(0);
                int currentBet = playerBets.getOrDefault(currentPlayer.getSeatId(), 0);
                int callAmount = Math.min(highestBet - currentBet, currentPlayer.getStack());
                if (callAmount <= 0) return;


                int beforeStack = currentPlayer.getStack();
                processBet(callAmount);

                if (beforeStack - callAmount <= 0 || currentPlayer.getStack() == 0) {
                    setCurrentPlayerAllIn();
                }
            }

            case RAISE -> {
                int highestBet = playerBets.values().stream().max(Integer::compareTo).orElse(0);
                int currentBet = playerBets.getOrDefault(currentPlayer.getSeatId(), 0);
                int minRaise = Math.max(0, highestBet - currentBet);

                if (amount <= minRaise && amount < currentPlayer.getStack()) {
                    LOG.infov("Invalid RAISE: below minimum raise {0}", minRaise);
                    return;
                }

                // --- Edge case: everyone else is all-in ---
                boolean everyoneElseAllIn = originalPlayerList.stream()
                    .filter(p -> p.isInHand() && p.getSeatId() != currentPlayer.getSeatId())
                    .allMatch(GamePlayer::isAllIn);

                if (everyoneElseAllIn) {
                    int maxCall = originalPlayerList.stream()
                        .filter(p -> p.isInHand() && p.getSeatId() != currentPlayer.getSeatId())
                        .mapToInt(p -> playerBets.getOrDefault(p.getSeatId(), 0))
                        .max().orElse(0);

                    int callAmount = Math.min(maxCall - playerBets.getOrDefault(currentPlayer.getSeatId(), 0), currentPlayer.getStack());
                    processBet(callAmount);

                    LOG.infov("All others all-in → treating RAISE as CALL of {0}", callAmount);

                    if (currentPlayer.getStack() == 0) setCurrentPlayerAllIn();

                    currentQueue.clear(); // no one left to act
                    startShowdownRevealSequence();
                    return;
                }

                // --- Normal raise ---
                int raiseAmount = Math.min(amount, currentPlayer.getStack());
                processBet(raiseAmount);

                lastRaiseSeat = currentPlayer.getSeatId();
                lastAggressorSeat = currentPlayer.getSeatId();

                if (currentPlayer.getStack() == 0) {
                    setCurrentPlayerAllIn();
                } else {
                    currentPlayer.setAllIn(false);
                }

                if (currentPlayer.isAllIn()) {
                    currentQueue.remove(currentPlayer);
                }

                resetActedQueue();
            }

            case ALL_IN -> {
                int allInAmount = currentPlayer.getStack();
                if (allInAmount <= 0) return;

                setCurrentPlayerAllIn();
                processBet(allInAmount);
            }

            case REVEAL_CARDS -> currentPlayer.setRevealApproved(true);
            case AUTO_MUCK -> currentPlayer.setRevealApproved(false);

            default -> LOG.infov("Action {0} ignored in current phase.", actionType);
        }

        currentPlayer.setTimeoutActed(isTimeoutActed);

        // ⚡ OPTIMIZED: Single combined message instead of two separate ones
        table.sendPlayerActionUpdate(currentPlayer, actionType, amount, isTimeoutActed, communityCards, playerBets);

        long inHandCount = originalPlayerList.stream()
            .filter(GamePlayer::isInHand)
            .count();

        if (inHandCount <= 1) {
            startShowdownRevealSequence();
            return;
        }

        long nonAllInPlayersInHand = originalPlayerList.stream()
            .filter(p -> p.isInHand() && !p.isAllIn())
            .count();

        boolean allPlayersActed = currentQueue.isEmpty();
        LOG.infov("Non-all-in players remaining in hand: {0}", nonAllInPlayersInHand);

        if (nonAllInPlayersInHand <= 1 && allPlayersActed) {
            LOG.infov("All active players are all-in. Starting showdown.");
            startShowdownRevealSequence();
            return;
        }

        
        long duration = (System.nanoTime() - startTime) / 1_000_000;
        LOG.infov("✅ [ACTION COMPLETE] player=%s, action=%s, processingTime=%dms",
                currentPlayer.getUser().getUsername(), actionType, duration);
        
        promptNextPlayer();
    }

    private void processBet(int amount) {
        currentPlayer.deductFromStack(amount);
        currentPlayer.addToTotalContribution(amount);

        int currentBet = playerBets.getOrDefault(currentPlayer.getSeatId(), 0);
        playerBets.put(currentPlayer.getSeatId(), currentBet + amount);

        BigDecimal jackpotContribution = BigDecimal.valueOf(amount).multiply(JACKPOT_RATE);
        userService.contributeToJackpot(jackpotContribution);

        int contributionInt = jackpotContribution.intValue();
        currentPlayer.setTotalJackpotContribution(
            currentPlayer.getTotalJackpotContribution() + contributionInt
        );
        
        // ⚡ FIX: Automatically set all-in flag when stack reaches 0
        if (currentPlayer.getStack() == 0) {
            setCurrentPlayerAllIn();
        }
    }

    private void resetActedQueue() {
        actedQueue.clear();
        currentQueue.clear();

        int highestBet = playerBets.values().stream().max(Integer::compareTo).orElse(0);

        // Find all players who still need to act (in-hand, not all-in, and bet < highest bet)
        List<GamePlayer> toActPlayers = originalPlayerList.stream()
                .filter(p -> p.isInHand() && !p.isAllIn() && playerBets.getOrDefault(p.getSeatId(), 0) < highestBet)
                .toList();

        if (toActPlayers.isEmpty()) return;

        // Find last aggressor index
        int aggressorIndex = -1;
        for (int i = 0; i < originalPlayerList.size(); i++) {
            if (originalPlayerList.get(i).getSeatId() == lastAggressorSeat) {
                aggressorIndex = i;
                break;
            }
        }

        if (aggressorIndex == -1) {
            currentQueue.addAll(toActPlayers);
            return;
        }

        int total = originalPlayerList.size();
        for (int i = 1; i <= total; i++) {
            int idx = (aggressorIndex + i) % total;
            GamePlayer p = originalPlayerList.get(idx);
            if (toActPlayers.contains(p)) {
                currentQueue.add(p);
            }
        }

        LOG.infov("Queue rebuilt. Next up: {0}",
                currentQueue.stream().map(p -> p.getUser().getUsername()).toList());
    }
   
    private void dealCards() {
        String variant = table.getGameVariant();  
        int holeCardsCount = variant.equals(GameVariant.OMAHA.name()) ? 4 : 2;
        List<GameCard> usedCards = new ArrayList<>();

        for (GamePlayer player : originalPlayerList) {
            for (int i = 0; i < holeCardsCount; i++) {
                GameCard card = deck.drawCard();
                player.addCard(card);
                usedCards.add(card); 
            }
            player.setInHand(true);

            LOG.infov("Player {0} has {1} cards: {2}",
                player.getUser().getUsername(),
                player.getHoleCards().size(),
                player.getHoleCards());
        }

        table.sendPersonalHoleCardsToPlayers();
    }

    private void advanceGameState() {
        for (Integer bet : playerBets.values()) {
            pot += bet;
        }

        if (!State.SHOWDOWN.equals(state) && !State.FINISHED.equals(state)) {
            sidePots.clear();
            sidePots.addAll(createSidePots());
        }

        playerBets.clear();

        switch (state) {
            case WAITING_FOR_PLAYERS -> {
                LOG.infov("Waiting for players to join for session {0}", sessionId);
            }
            case POSTING_BLINDS -> {
                LOG.infov("Posting blinds for session {0}", sessionId);
            }
            case PRE_FLOP -> {
                state = State.FLOP;
                LOG.infov("Transitioning to FLOP for session {0}", sessionId);
                communityCards.add(destinedCommunityCards.poll());
                communityCards.add(destinedCommunityCards.poll());
                communityCards.add(destinedCommunityCards.poll());
            }
            case FLOP -> {
                state = State.TURN;
                LOG.infov("Transitioning to TURN for session {0}", sessionId);
                communityCards.add(destinedCommunityCards.poll());
            }
            case TURN -> {
                state = State.RIVER;
                LOG.infov("Transitioning to RIVER for session {0}", sessionId);
                communityCards.add(destinedCommunityCards.poll());
            }
            case RIVER -> {
                state = State.SHOWDOWN;
                LOG.infov("Transitioning to SHOWDOWN for session {0}", sessionId);
                startShowdownRevealSequence();
                return; 
            }
            case SHOWDOWN -> handleShowdown();
            case FINISHED -> handleFinishedState();
        }

        if (!State.SHOWDOWN.equals(state) && !State.FINISHED.equals(state)) {
            rotateQueue(dealerSeatIndex); // ✅ FIX: Post-flop starts after dealer (SB first in multi, BB first in heads-up)

            for (GamePlayer gp : table.getSeats().values()) {
                LOG.infov("After rotateQueue - Seat {0}: user={1}, inHand={2}, folded={3}",
                    gp.getSeatId(),
                    gp.getUser() != null ? gp.getUser().getUsername() : "empty",
                    gp.isInHand(),
                    !gp.isInHand());
            }

            promptNextPlayer();
        }

        handleGameStateUpdates();
    }

    private void handleGameStateUpdates() {
        LOG.infov("handleGameStateUpdates called. Current state: {0}", state);
        table.sendGameStateUpdateToParticipants(state, communityCards);
    }

    private void handleShowdown() {
        if (!showdownStarted) {
            startShowdownRevealSequence(); 
        }
    }

    private void handleFinishedState() {
        state = State.FINISHED;
        handleGameStateUpdates();

        boolean isFolded = originalPlayerList.stream()
                .filter(GamePlayer::isInHand)
                .count() < 2;

        fireOnGameFinishedCallbacks();

        table.markZeroStackPlayersAtHandEnd();

        showdownScheduler.schedule(() -> {
            LOG.infov("Starting next game for table {0}", table.getTableName());
            table.startNextGame(isFolded);
            winningsCalculated = false;
        }, 3, TimeUnit.SECONDS); 
    }

    private boolean shouldAct() {
        boolean shouldAct = true;
        int nonAllInPlayers = (int) originalPlayerList.stream()
                .filter(player -> player.isInHand() && !player.isAllIn())
                .count();
        if (nonAllInPlayers == 0) {
            LOG.infov("No non-all-in players left in session {0}, skipping action for current player {1}",
                    sessionId, currentPlayer.getUser().getUsername());
            shouldAct = false;
        } else if (nonAllInPlayers == 1) {
            int maxBet = playerBets.values().stream().max(Integer::compareTo).orElse(0);
            if (playerBets.getOrDefault(currentPlayer.getSeatId(), 0) >= maxBet) {
                shouldAct = false;
            }
        }
        return shouldAct;
    }
    
    private List<GameSidePot> createSidePots() {
        List<GameSidePot> pots = new ArrayList<>();
        List<GamePlayer> playersInHand = originalPlayerList.stream()
            .filter(GamePlayer::isInHand)
            .collect(Collectors.toList());

        if (playersInHand.isEmpty()) {
            return pots;
        }

        // Get all unique contribution levels, sorted
        List<Integer> contributions = playersInHand.stream()
            .map(GamePlayer::getTotalContribution)
            .sorted()
            .distinct()
            .toList();

        // ✅ FIX: Handle uncalled bets
        // If only 1 player left in hand, or if there's an uncalled bet situation
        if (playersInHand.size() == 1) {
            // Everyone folded, return everything to the last player
            GamePlayer lastPlayer = playersInHand.get(0);
            int totalPot = originalPlayerList.stream()
                .mapToInt(GamePlayer::getTotalContribution)
                .sum();
            
            GameSidePot mainPot = new GameSidePot(totalPot, List.of(lastPlayer));
            mainPot.setMainPot(true);
            pots.add(mainPot);
            return pots;
        }

        // ✅ FIX: Return uncalled bets before creating pots
        // Find the highest contribution and second highest
        int highestContribution = contributions.get(contributions.size() - 1);
        int secondHighestContribution = contributions.size() > 1 ? 
            contributions.get(contributions.size() - 2) : 0;

        // Count how many players can call the highest bet
        long playersAtHighestLevel = playersInHand.stream()
            .filter(p -> p.getTotalContribution() == highestContribution)
            .count();

        // If only 1 player at highest level, they have an uncalled bet
        if (playersAtHighestLevel == 1) {
            GamePlayer playerWithUncalledBet = playersInHand.stream()
                .filter(p -> p.getTotalContribution() == highestContribution)
                .findFirst()
                .orElse(null);

            if (playerWithUncalledBet != null) {
                int uncalledAmount = highestContribution - secondHighestContribution;
                
                LOG.infov("🔙 [UNCALLED BET] Returning {0} to player {1} (bet {2}, highest call {3})",
                    uncalledAmount, 
                    playerWithUncalledBet.getUser().getUsername(),
                    highestContribution,
                    secondHighestContribution);

                // Return the uncalled bet as winnings (not directly to stack to avoid double-counting)
                playerWithUncalledBet.setWinnings(playerWithUncalledBet.getWinnings() + uncalledAmount);
                // Reduce their contribution for pot calculation
                playerWithUncalledBet.setTotalContribution(secondHighestContribution);
                
                // Remove the highest contribution level since it's uncalled
                contributions = playersInHand.stream()
                    .map(GamePlayer::getTotalContribution)
                    .sorted()
                    .distinct()
                    .toList();
            }
        }

        // Now create side pots normally
        int previous = 0;
        for (int contribution : contributions) {
            int potAmount = 0;
            List<GamePlayer> eligible = new ArrayList<>();
            
            for (GamePlayer player : playersInHand) {
                int diff = Math.min(player.getTotalContribution(), contribution) - previous;
                if (diff > 0) {
                    potAmount += diff;
                    eligible.add(player);
                }
            }
            
            if (potAmount > 0 && !eligible.isEmpty()) {
                previous = contribution;
                GameSidePot pot = new GameSidePot(potAmount, eligible);
                if (pots.isEmpty()) pot.setMainPot(true);
                pots.add(pot);
                
                LOG.infov("💰 Created {0}: Amount={1}, Eligible={2}",
                    pot.isMainPot() ? "MAIN POT" : "SIDE POT",
                    potAmount,
                    eligible.stream().map(p -> p.getUser().getUsername()).toList());
            }
        }
        
        return pots;
    }
    
  public void calculateWinningsAndRankHands() {
    double rakePercent = table.getRakePercent();

    List<GamePlayer> activePlayers = originalPlayerList.stream()
            .filter(GamePlayer::isInHand)
            .toList();

    // Case: Only 1 active player
    if (activePlayers.size() == 1) {
        GamePlayer winner = activePlayers.get(0);
        winner.setIsWinner(true);
        winner.setRevealApproved(true);

        int totalPot = originalPlayerList.stream()
                .mapToInt(GamePlayer::getTotalContribution)
                .sum();

        winner.setWinnings(totalPot);
        winner.setNetResult(totalPot - winner.getTotalContribution());
        winner.setBestHandCards(winner.getHoleCards());

        sidePots.clear();
        return;
    }

    // Evaluate best hands for all active players
    for (GamePlayer player : originalPlayerList) {
        if (player.isInHand() && player.getHoleCards() != null && !player.getHoleCards().isEmpty()) {
            List<GameCard> holeCards = player.getHoleCards();
            GameHand bestHand = null;
            List<GameCard> bestHoleCards = List.of();

            for (int i = 0; i < holeCards.size(); i++) {
                for (int j = i + 1; j < holeCards.size(); j++) {
                    List<GameCard> combo = List.of(holeCards.get(i), holeCards.get(j));
                    List<GameCard> fullHand = Stream.concat(combo.stream(), communityCards.stream()).toList();
                    GameHand hand = GameHandEvaluator.evaluate(fullHand);

                    if (hand != null && (bestHand == null || hand.compareTo(bestHand) > 0)) {
                        bestHand = hand;
                        bestHoleCards = combo;
                    }
                }
            }

            player.setHand(bestHand);
            player.setBestHandCards(bestHoleCards);
        } else {
            player.setHand(null);
            player.setBestHandCards(List.of());
        }
    }

    // Clear and create side pots
    List<GameSidePot> allSidePots = createSidePots();
    sidePots.clear();
    sidePots.addAll(allSidePots);

    // Distribute each side pot
    for (GameSidePot sidePot : sidePots) {
        List<GamePlayer> eligiblePlayers = sidePot.getEligiblePlayers().stream()
                .filter(GamePlayer::isInHand)
                .toList();
        if (eligiblePlayers.isEmpty()) continue;

        GameHand bestHandInPot = null;
        List<GamePlayer> winners = new ArrayList<>();
        for (GamePlayer player : eligiblePlayers) {
            GameHand playerHand = player.getHand();
            if (playerHand == null) continue;

            if (bestHandInPot == null || playerHand.compareTo(bestHandInPot) > 0) {
                bestHandInPot = playerHand;
                winners.clear();
                winners.add(player);
            } else if (playerHand.compareTo(bestHandInPot) == 0) {
                winners.add(player);
            }
        }

        sidePot.addWinners(winners);

        int originalPot = sidePot.getAmount();

        int rake = 0;
        if (sidePot.isMainPot()) {
            rake = (int) (originalPot * rakePercent);
            table.addRakeCollected(rake);
        }

        int distributablePot = originalPot - rake;
        int splitAmount = winners.isEmpty() ? 0 : distributablePot / winners.size();
        int remainder = winners.isEmpty() ? 0 : distributablePot % winners.size();

        sidePot.setWinningsPerPlayer(splitAmount);

        // Sort winners for remainder distribution
        if (remainder > 0) {
            int maxPlayers = table.getMaxPlayers();
            int dealerSeat = table.getCurrentDealer();
            winners.sort((a, b) -> {
                int posA = (a.getSeatId() - dealerSeat + maxPlayers) % maxPlayers;
                int posB = (b.getSeatId() - dealerSeat + maxPlayers) % maxPlayers;
                return Integer.compare(posA, posB);
            });
        }

        int minContributionInPot = eligiblePlayers.stream()
                .mapToInt(GamePlayer::getTotalContribution)
                .min()
                .orElse(0);

        // Assign winnings to winners
        for (int i = 0; i < winners.size(); i++) {
            GamePlayer winner = winners.get(i);
            int award = splitAmount + (i < remainder ? 1 : 0);
            winner.setWinnings(winner.getWinnings() + award);

            int contributionToPot = Math.min(winner.getTotalContribution(), minContributionInPot);
            winner.setNetResult(winner.getNetResult() + award - contributionToPot);
            winner.setIsWinner(true);

            if (winner.getBestHandCards() == null || winner.getBestHandCards().isEmpty()) {
                List<GameCard> winningHoleCards = List.of();
                if (winner.getHand() != null && winner.getHand().getRankCards() != null) {
                    winningHoleCards = winner.getHand().getRankCards().stream()
                            .filter(winner.getHoleCards()::contains)
                            .toList();
                }
                winner.setBestHandCards(winningHoleCards);
            }
        }

        // Determine winning community cards
        List<GameCard> winningCommunityCards = new ArrayList<>();
        if (!winners.isEmpty()) {
            GamePlayer firstWinner = winners.get(0);
            GameHand bestHand = firstWinner.getHand();
            if (bestHand != null && bestHand.getRankCards() != null) {
                winningCommunityCards = bestHand.getRankCards().stream()
                        .filter(card -> !firstWinner.getHoleCards().contains(card))
                        .toList();
            }
        }
        sidePot.setWinningCommunityCards(winningCommunityCards);
    }

    // ✅ Calculate netResult for all players, including losers
    for (GamePlayer player : originalPlayerList) {
        int totalContrib = player.getTotalContribution();
        int totalWinnings = player.getWinnings();
        player.setNetResult(totalWinnings - totalContrib); // now losers have correct negative netResult
    }

    LOG.infov("Winnings calculated for session {0}: {1}", sessionId,
            originalPlayerList.stream()
                    .map(p -> p.getUser().getUsername() + "=" + p.getWinnings() + "/" + p.getNetResult())
                    .toList());
}


    private void updateStacks() {
        LOG.infov("Updating player stacks for session {0}", sessionId);

        for (GamePlayer player : originalPlayerList) {
            int winnings = player.getWinnings();
            int oldStack = player.getStack();
            int newStack = oldStack + winnings;

            player.setStack(newStack);

            int net = player.getNetResult();
            LOG.infov("Player {0} net result: {1}, session: {2}", 
                player.getUser().getUsername(), net, sessionId);

            if (net < 0) {
                int lostAmount = -net;
                int bonus = (int) Math.floor(lostAmount * LOSS_BONUS_RATE);

                if (bonus > 0) {
                    userService.addBonus(
                        player.getUser().getUserId(),
                        bonus,
                        "LOSS_COMPENSATION",
                        sessionId
                    );

                    LOG.infov(
                        "Loss bonus awarded: user={0}, lost={1}, bonus={2}",
                        player.getUser().getUsername(),
                        lostAmount,
                        bonus
                    );
                }
            }

            LOG.infov("Player {0} new stack: {1}", player.getUser().getUsername(), newStack);
        }

        if (table != null) {
            table.propagateCombinedPotUpdate(revealedHands, sidePots);
        }
    }

    public int getPlayersInHandCount() {
        return (int) originalPlayerList.stream()
            .filter(GamePlayer::isInHand)
            .count();
    }

    private void setCurrentPlayerAllIn() {
        currentPlayer.setAllIn(true);
    }

    public JsonObject createSessionDetails() {
        try {
            JsonObject details = new JsonObject();
            details.put("pots", sidePots);
            details.put("rake", totalRake);
            details.put("hands", revealedHands);
            details.put("players", originalPlayerList.stream()
                    .map(JsonObject::mapFrom)
                    .toList());
            return details;
        } catch (Exception e) {
            LOG.errorv(e, "Failed to create session details for session {0}", sessionId);
            return new JsonObject().put("error", "Failed to create session details");
        }
    }

    public void onGameFinished(Runnable callback) {
        if (state == State.FINISHED) {
            callback.run();
        } else {
            onFinishCallbacks.add(callback);
        }
    }

    private void fireOnGameFinishedCallbacks() {
        for (Runnable callback : onFinishCallbacks) {
            callback.run();
        }
        onFinishCallbacks.clear();
    }
    
    public boolean isWinner(GamePlayer player) {
        for (GameSidePot sidePot : sidePots) {
            for (GamePlayer gamePlayer : sidePot.getWinners()) {
                if (gamePlayer.getUser().getUserId() == player.getUser().getUserId()) {
                    return true; 
                }
            }
        }
        return false; 
    }

    public double calculateWinningPercentage(GamePlayer bot, List<GameCard> destinedCommunityCards, Map<Integer, GamePlayer> seats, int simulations) {
        int wins = 0;
        int ties = 0;

        List<GameCard> botHand = new ArrayList<>(bot.getHoleCards());
        botHand.addAll(destinedCommunityCards);
        GameHand botBestHand = GameHandEvaluator.evaluate(botHand);

        List<GameCard> usedCards = new ArrayList<>(bot.getHoleCards());
        usedCards.addAll(destinedCommunityCards);

        for (int i = 0; i < simulations; i++) {
            boolean botWinsThisRound = true;

            for (Map.Entry<Integer, GamePlayer> entry : seats.entrySet()) {
                GamePlayer opponent = entry.getValue();
                if (opponent == null || !opponent.isInHand() || opponent == bot) continue;

                List<GameCard> opponentHand = new ArrayList<>();
                if (opponent.getHoleCards() != null && !opponent.getHoleCards().isEmpty()) {
                    opponentHand.addAll(opponent.getHoleCards()); // known cards
                } else {
                    // draw 2 random cards not in usedCards
                    opponentHand.addAll(drawRandomHoleCardsExcluding(usedCards));
                }

                List<GameCard> fullOpponentHand = new ArrayList<>(opponentHand);
                fullOpponentHand.addAll(destinedCommunityCards);

                GameHand opponentBestHand = GameHandEvaluator.evaluate(fullOpponentHand);

                int cmp = botBestHand.compareTo(opponentBestHand);
                if (cmp < 0) {
                    botWinsThisRound = false;
                    break;
                } else if (cmp == 0) {
                    ties++;
                }
            }

            if (botWinsThisRound) wins++;
        }

        return (wins + ties * 0.5) / simulations;
    }

    public List<GameCard> drawRandomHoleCardsExcluding(List<GameCard> usedCards) {
        List<GameCard> deck = GameCard.fullDeck(); // assume all 52 cards
        deck.removeAll(usedCards);

        Collections.shuffle(deck);
        return deck.subList(0, 2); // draw 2 cards
    }

    private enum PreflopCategory {
        TOP_PAIR,
        PREMIUM_PAIR,
        Strong,
        OTHER
    }

    private boolean isStrongCombo(int r1, int r2) {

        int[][] strong = {
            {14,13}, {14,12}, {14,11}, {14,10},   
            {13,12}, {13,11}, {13,10}, {13,9},           
            {12,11}, {12,10}, {12,9}, {12,8},                   
            {11,10}, {11,9}, {11,8}, {11,7},                       
            {10,9},  {10,8}, {10,7}, {10,6}                       
        };

        for (int[] c : strong) {
            if ((r1 == c[0] && r2 == c[1]) ||
                (r1 == c[1] && r2 == c[0])) {
                return true;
            }
        }

        return false;
    }

    private PreflopCategory classifyPreflop(GamePlayer p) {
        GameCard c1 = p.getHoleCards().get(0);
        GameCard c2 = p.getHoleCards().get(1);

        int r1 = c1.getRank().getValue();
        int r2 = c2.getRank().getValue();

        if (r1 == r2) {
            if (r1 >= 12) {  
                return PreflopCategory.TOP_PAIR;
            }

            if (r1 >= 2) {
                return PreflopCategory.PREMIUM_PAIR;
            }
        }
        if (isStrongCombo(r1, r2))
            return PreflopCategory.Strong;

        return PreflopCategory.OTHER;
    }

    private enum PostflopStrength {
        NUTS,
        STRONG,
        MEDIUM,
        WEAK,
        OTHER,
    }

    private PostflopStrength evaluatePostflop(GamePlayer player) {

        List<GameCard> hole = player.getHoleCards();
        List<GameCard> board = getCommunityCards();

        List<GameCard> combined = new ArrayList<>();
        combined.addAll(hole);
        combined.addAll(board);

        GameHand best = GameHandEvaluator.evaluate(combined);
        GameHandRank rank = best.getRank();

        switch (rank) {

            case ROYAL_FLUSH:
            case STRAIGHT_FLUSH:
            case FOUR_OF_A_KIND:
            case FULL_HOUSE:
                return PostflopStrength.NUTS;

            case FLUSH:
            case STRAIGHT:
            case THREE_OF_A_KIND:
                return PostflopStrength.STRONG;

            case TWO_PAIR:
                return PostflopStrength.MEDIUM;
            case ONE_PAIR:
                return PostflopStrength.WEAK;

            default:
                return PostflopStrength.OTHER;
        }
    }

    private void simulateGame(GamePlayer botPlayer) {
        try {
            Thread.sleep(RANDOM.nextInt(2000, 3000));

            if (botPlayer == null) return;
            if (!botPlayer.isInHand() || botPlayer.isAllIn()) return;
            if (getState() == State.SHOWDOWN || getState() == State.FINISHED) return;

            int bb = table.getBigBlind();
            int botStack = botPlayer.getStack();
            int botBet = getPlayerBets().getOrDefault(botPlayer.getSeatId(), 0);
            int highestBet = getPlayerBets().values().stream().max(Integer::compareTo).orElse(0);
            int callAmount = Math.max(0, highestBet - botBet);

            boolean preflop = getState() == State.PRE_FLOP;
            PreflopCategory cat = classifyPreflop(botPlayer);

            int pot = getPotSize();

            int minRaise = Math.min(2 * bb, botStack);
            int minAllowedRaise = highestBet + minRaise;

            int raisePot = Math.min(botStack, Math.max(minAllowedRaise, callAmount + pot));
            // int raise75  = Math.min(botStack, Math.max(minAllowedRaise, callAmount + (int)(pot * 0.75)));
            // int raise50  = Math.min(botStack, Math.max(minAllowedRaise, callAmount + (int)(pot * 0.50)));

            ActionType action = ActionType.FOLD;
            int amount = 0;

            if (preflop) {

                switch (cat) {

                    case TOP_PAIR:
                        action = ActionType.RAISE;
                        amount = raisePot;
                        break;

                    case PREMIUM_PAIR:
                        if (callAmount == 0) {
                            action = ActionType.CHECK;
                            amount = 0;
                        } else {
                            action = ActionType.CALL;
                            amount = Math.min(callAmount, botStack);
                        }
                        break;

                    case Strong:
                        if (callAmount == 0) {
                            action = ActionType.CHECK;
                            amount = 0;
                        } else {
                            action = ActionType.CALL;
                            amount = Math.min(callAmount, botStack);
                        }
                        break;

                    default:
                        if (callAmount == 0) {
                            action = ActionType.CHECK;
                            amount = 0;
                        } else {
                            action = ActionType.FOLD;
                            amount = 0;
                        }
                        break;
                }

            } else {

                PostflopStrength pf = evaluatePostflop(botPlayer);
                boolean facingRaise = callAmount > 0;
                boolean canCall = callAmount > 0 && callAmount <= botStack;

                switch (pf) {

                    case NUTS:
                    case STRONG:
                        if(facingRaise){
                            action = ActionType.CALL;
                            amount = Math.min(callAmount, botStack);
                        }
                        if (canCall) {
                            action = ActionType.CALL;
                            amount = Math.min(callAmount, botStack);
                        } else {
                            action = ActionType.RAISE;
                            amount = raisePot;
                        }
                        break;

                    case MEDIUM:
                        if (facingRaise) {
                            action = ActionType.CALL;
                            amount = Math.min(callAmount, botStack);
                        } else {
                            action = ActionType.RAISE;
                            amount = raisePot;
                        }
                        break;

                    case WEAK:
                        if (facingRaise) {
                            action = ActionType.FOLD;
                            amount = 0;

                        } else {
                            action = ActionType.RAISE;
                            amount = raisePot;
                        }
                        break;

                    case OTHER:
                        if (facingRaise) {
                            action = ActionType.FOLD;
                            amount = 0;

                        } else {
                            action = ActionType.CHECK;
                            amount = 0;
                        }
                        break;


                    default:
                        if (callAmount == 0) {
                            action = ActionType.CHECK;
                            amount = 0;
                        } else {
                            action = ActionType.FOLD;
                            amount = 0;
                        }
                        break;
                }
            }

            receivePlayerAction(botPlayer.getUser().getUserId(), action, amount, false);

        } catch (InterruptedException ignored) {}
    }

    // private void simulateGame(GamePlayer botPlayer) {
    //     try {
    //         Thread.sleep(RANDOM.nextInt(2000, 4000));
    //         if (botPlayer == null) return;
    //         if (!botPlayer.isInHand() || botPlayer.isAllIn()) return;
    //         if (state == State.SHOWDOWN || state == State.FINISHED) return;

    //         int bb = table.getBigBlind();
    //         int sb = table.getSmallBlind();
    //         int botStack = botPlayer.getStack();

    //         Map<Integer, GamePlayer> seats = table.getSeats();
    //         List<GameCard> community = getDestinedCommunityCardList();

    //         int botBet = getPlayerBets().getOrDefault(botPlayer.getSeatId(), 0);
    //         int highestBet = getPlayerBets().values().stream().max(Integer::compareTo).orElse(0);
    //         int callAmount = Math.max(0, highestBet - botBet);

    //         double handStrength = estimateHandStrength(botPlayer.getHoleCards());
    //         double winPct = calculateWinningPercentage(botPlayer, community, seats, 1000);

    //         boolean preflop = (state == State.PRE_FLOP);

    //         int pot = getPotSize();
    //         double potOdds = callAmount == 0 ? 0 : (double) callAmount / (pot + callAmount);

    //         int minRaise = Math.min(2 * bb, botStack);
    //         int minAllowedRaise = highestBet + minRaise;

    //         int raiseAllIn = botStack;
    //         int raisePot = Math.min(botStack, Math.max(minAllowedRaise, callAmount + pot));
    //         int raise75 = Math.min(botStack, Math.max(minAllowedRaise, callAmount + (int)(pot * 0.75)));
    //         int raise50 = Math.min(botStack, Math.max(minAllowedRaise, callAmount + (int)(pot * 0.50)));

    //         ActionType action;
    //         int amount;

    //         if (preflop) {

    //             boolean facingRaise = callAmount > bb;
    //             boolean facing3Bet = callAmount > 3 * bb;
    //             boolean facing4Bet = callAmount > 10 * bb;

    //             if (handStrength >= 0.90) {
    //                 if (facing4Bet) {
    //                     if (callAmount >= botStack) {
    //                         action = ActionType.ALL_IN;
    //                         amount = botStack;
    //                     } else {
    //                         action = ActionType.CALL;
    //                         amount = callAmount;
    //                     }
    //                 } else if (facing3Bet) {
    //                     action = ActionType.RAISE;
    //                     amount = Math.min(botStack, highestBet * 3);
    //                 } else if (facingRaise) {
    //                     action = ActionType.RAISE;
    //                     amount = Math.min(botStack, highestBet * 3);
    //                 } else {
    //                     action = ActionType.RAISE;
    //                     amount = raisePot;
    //                 }
    //             }
    //             else if (handStrength >= 0.75) {
    //                 if (facing4Bet) {
    //                     if (RANDOM.nextDouble() < 0.30 && handStrength > 0.78) {
    //                         action = ActionType.CALL;
    //                         amount = callAmount;
    //                     } else {
    //                         action = ActionType.FOLD;
    //                         amount = 0;
    //                     }
    //                 } else if (facing3Bet) {
    //                     if (callAmount <= botStack * 0.30) {
    //                         action = ActionType.CALL;
    //                         amount = callAmount;
    //                     } else {
    //                         action = ActionType.FOLD;
    //                         amount = 0;
    //                     }
    //                 } else if (facingRaise) {
    //                     action = ActionType.RAISE;
    //                     amount = Math.min(botStack, highestBet * 3);
    //                 } else {
    //                     action = ActionType.RAISE;
    //                     amount = raise75;
    //                 }
    //             }
    //             else if (handStrength >= 0.60) {
    //                 if (facingRaise) {
    //                     if (RANDOM.nextDouble() < 0.20) {
    //                         action = ActionType.RAISE;
    //                         amount = Math.min(botStack, highestBet * 3);
    //                     } else {
    //                         if (potOdds < 0.20 && callAmount <= botStack * 0.20) {
    //                             action = ActionType.CALL;
    //                             amount = callAmount;
    //                         } else {
    //                             action = ActionType.FOLD;
    //                             amount = 0;
    //                         }
    //                     }
    //                 } else {
    //                     if (callAmount == 0) {
    //                         action = ActionType.CHECK;
    //                         amount = 0;
    //                     } else if (potOdds < 0.18) {
    //                         action = ActionType.CALL;
    //                         amount = callAmount;
    //                     } else {
    //                         action = ActionType.FOLD;
    //                         amount = 0;
    //                     }
    //                 }
    //             }
    //             else if (handStrength >= 0.40) {
    //                 if (facingRaise) {
    //                     if (potOdds < 0.16 && callAmount <= sb * 3) {
    //                         action = ActionType.CALL;
    //                         amount = callAmount;
    //                     } else {
    //                         action = ActionType.FOLD;
    //                         amount = 0;
    //                     }
    //                 } else {
    //                     action = ActionType.CHECK;
    //                     amount = 0;
    //                 }
    //             }
    //             else {
    //                 if (callAmount == 0) {
    //                     action = ActionType.CHECK;
    //                     amount = 0;
    //                 } else {
    //                     action = ActionType.FOLD;
    //                     amount = 0;
    //                 }
    //             }
    //         }

    //         else {
    //             if (winPct >= 0.85) {
    //                 if (callAmount == 0) { action = ActionType.RAISE; amount = raisePot; }
    //                 else if (RANDOM.nextDouble() < 0.35) { action = ActionType.ALL_IN; amount = raiseAllIn; }
    //                 else { action = ActionType.RAISE; amount = raisePot; }
    //             }
    //             else if (winPct >= 0.65) {
    //                 if (callAmount == 0) {
    //                     if (RANDOM.nextDouble() < 0.40) { action = ActionType.RAISE; amount = raise75; }
    //                     else { action = ActionType.CHECK; amount = 0; }
    //                 } else {
    //                     if (RANDOM.nextDouble() < 0.30) { action = ActionType.RAISE; amount = raise50; }
    //                     else { action = ActionType.CALL; amount = Math.min(callAmount, botStack); }
    //                 }
    //             }
    //             else if (winPct >= 0.45) {
    //                 if (callAmount == 0) {
    //                     if (RANDOM.nextDouble() < 0.15) { action = ActionType.RAISE; amount = raise50; }
    //                     else { action = ActionType.CHECK; amount = 0; }
    //                 } else if (potOdds <= 0.25) {
    //                     action = ActionType.CALL; amount = Math.min(callAmount, botStack);
    //                 } else {
    //                     action = ActionType.FOLD; amount = 0;
    //                 }
    //             }
    //             else if (winPct >= 0.25) {
    //                 if (callAmount == 0) {
    //                     if (RANDOM.nextDouble() < 0.05) { action = ActionType.RAISE; amount = raise50; }
    //                     else { action = ActionType.CHECK; amount = 0; }
    //                 } else if (potOdds <= 0.12) {
    //                     action = ActionType.CALL; amount = Math.min(callAmount, botStack);
    //                 } else {
    //                     action = ActionType.FOLD; amount = 0;
    //                 }
    //             }
    //             else {
    //                 if (callAmount == 0) { action = ActionType.CHECK; amount = 0; }
    //                 else { action = ActionType.FOLD; amount = 0; }
    //             }
    //         }

    //         if (callAmount > 0 && action == ActionType.CHECK) {
    //             action = ActionType.CALL;
    //             amount = Math.min(callAmount, botStack);
    //         }

    //         if (action == ActionType.RAISE && amount < minAllowedRaise) {
    //             amount = minAllowedRaise;
    //         }

    //         if (action == ActionType.CALL) {
    //             amount = Math.min(amount, botStack);
    //         }
            
    //         if (state == State.SHOWDOWN || state == State.FINISHED) return;

    //         receivePlayerAction(botPlayer.getUser().getUserId(), action, amount, false);

    //     } catch (InterruptedException ignored) {}
    // }

    public Map<Integer, Tuple3<Double, Double, Double>> getMonteCarloValues() {
        return monteCarloValues;
    }

    public String getSessionId() {
        return sessionId;
    }

    public GameTable getTable() {
        return table;
    }

    public List<GamePlayer> getOriginalPlayerList() {
        return originalPlayerList;
    }

    public State getState() {
        return state;
    }

    public GamePlayer getCurrentPlayer() {
        return currentPlayer;
    }

    public int getPot() {
        return pot;
    }

    public Queue<GamePlayer> getCurrentQueue() {
        return currentQueue;
    }

    public Map<Integer, Integer> getPlayerBets() {
        return playerBets;
    }

    public List<GameCard> getCommunityCards() {
        return communityCards;
    }

    public List<GameCard> getDestinedCommunityCardList() {
        return destinedCommunityCardList;
    }

    public boolean isAllInFlip() {
        return isAllInFlip;
    }

    public void setAllInFlip(boolean allInFlip) {
        isAllInFlip = allInFlip;
    }

    public int getDealerSeatIndex() {
        return dealerSeatIndex;
    }

    public int getSmallBlindSeatIndex() {
        return smallBlindSeatIndex;
    }

    public int getBigBlindSeatIndex() {
        return bigBlindSeatIndex;
    }

    public List<GameSidePot> getSidePots() {
        return sidePots;
    }

    public Map<Integer, GamePlayer> getSeats() {
        return this.seats; 
    }

    public enum State {
        WAITING_FOR_PLAYERS,
        POSTING_BLINDS,
        PRE_FLOP,
        FLOP,
        TURN,
        RIVER,
        SHOWDOWN,
        FINISHED
    }

    public enum ActionType {
        FOLD,
        SMALL_BLIND,
        BIG_BLIND,
        CALL,
        RAISE,
        CHECK,
        REVEAL_CARDS,
        HIDE_CARDS,
        AUTO_MUCK,
        ALL_IN
    }

    public void setCurrentPlayer(GamePlayer player) {
        this.currentPlayer = player;
    }

    public boolean isFinished() {
        return state == State.FINISHED;
    }
    
    public int getPotSize() {
        int currentStreetBets = playerBets.values().stream().mapToInt(Integer::intValue).sum();
        return pot + currentStreetBets;
    }
}
    
