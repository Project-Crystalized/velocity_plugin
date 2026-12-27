package gg.crystalized;

import com.google.common.io.ByteArrayDataInput;
import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.velocitypowered.api.command.*;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.Component.translatable;

public class QueueSystem {
    private Velocity_plugin velocity;
    public ProxyServer server;
    public static List<GameQueue> queues = new ArrayList<>();
    // Last game queue each player was sent from, so the Requeue button can send
    // them back to the queue they came from. Cleared on disconnect.
    public static Map<UUID, queueTypes> lastGameQueue = new ConcurrentHashMap<>();

    // Online/offline cache for registered servers outside the queue pools
    // (e.g. lobby), so /queuestatus can show their state. Refreshed by ping;
    // absent entry means no ping has completed yet.
    public static Map<String, ServerStatus> otherServerStatus = new ConcurrentHashMap<>();

    static void updateOtherServerStatus(ProxyServer proxy) {
        for (RegisteredServer rs : proxy.getAllServers()) {
            if (queues.stream().anyMatch(q -> q.servers.stream().anyMatch(gs -> gs.server.equals(rs)))) {
                continue;
            }
            String name = rs.getServerInfo().getName();
            rs.ping().orTimeout(3, TimeUnit.SECONDS).whenComplete((ping, error) -> {
                otherServerStatus.put(name, error != null ? ServerStatus.OFFLINE : ServerStatus.ONLINE_AVAILABLE);
            });
        }
    }

    protected enum ServerStatus{
        ONLINE_AVAILABLE,
        ONLINE_INGAME,
        LOCKED,
        OFFLINE,
    }
    protected enum queueTypes{
        litestrike,
        litestrike_ranked,
        knockoff,
        crystalblitz,
        crystalblitz_duos,
    }

    // Litestrike servers can host multiple games at once; after dispatching a batch
    // we lock the server for this long so the backend can consume the batch before
    // another one is sent.
    static final long LITESTRIKE_LOCK_MILLIS = 15_000L;

    static boolean isLitestrikeQueue(queueTypes type) {
        return type == queueTypes.litestrike || type == queueTypes.litestrike_ranked;
    }

    static boolean isLitestrikeBackend(RegisteredServer server) {
        for (GameQueue q : queues) {
            if (!isLitestrikeQueue(q.type)) {
                continue;
            }
            for (GameServer s : q.servers) {
                if (s.server.equals(server)) {
                    return true;
                }
            }
        }
        return false;
    }

    static Set<UUID> readRoster(ByteArrayDataInput in) {
        String csv = in.readUTF();
        Set<UUID> roster = new HashSet<>();
        if (!csv.isEmpty()) {
            for (String uuid : csv.split(",")) {
                roster.add(UUID.fromString(uuid));
            }
        }
        return roster;
    }

    // Locks the server in both litestrike queues (each queue keeps its own GameServer wrapper).
    static void lockLitestrikeServer(RegisteredServer server, long millis) {
        long until = System.currentTimeMillis() + millis;
        for (GameQueue q : queues) {
            if (!isLitestrikeQueue(q.type)) {
                continue;
            }
            for (GameServer s : q.servers) {
                if (s.server.equals(server)) {
                    s.available = ServerStatus.LOCKED;
                    s.lockedUntil = until;
                }
            }
        }
    }

    public QueueSystem(ProxyServer server, Velocity_plugin plugin) {
        this.velocity = plugin;
        this.server = server;

        //NOTE: These need to be unique, no duplicates otherwise we may have issues with for loops and/or commands iterating through the queues list
        queues.add(new GameQueue(server, plugin, queueTypes.litestrike, 6, 10, translatable("crystalized.game.litestrike.name").color(NamedTextColor.GREEN), true));
        queues.add(new GameQueue(server, plugin, queueTypes.litestrike_ranked, 6, 10, text("Litestrike Ranked").color(NamedTextColor.GREEN), true));
        queues.add(new GameQueue(server, plugin, queueTypes.knockoff, 3, 12, translatable("crystalized.game.knockoff.name").color(NamedTextColor.GOLD), false));
        queues.add(new GameQueue(server, plugin, queueTypes.crystalblitz, 3, 16, translatable("crystalized.game.crystalblitz.name").color(NamedTextColor.LIGHT_PURPLE), false));

        CommandManager commandManager = server.getCommandManager();
        CommandMeta commandMetaQueue = commandManager.metaBuilder("queue").plugin(plugin).build();
        commandManager.register(commandMetaQueue, QueueCommand.createBrigadierCommand(server));

        CommandMeta commandMetaUnqueue = commandManager.metaBuilder("unqueue").plugin(plugin).build();
        commandManager.register(commandMetaUnqueue, QueueCommand.createUnQueueCommand(server));

        CommandMeta commandMetaRejoin = commandManager.metaBuilder("rejoin").plugin(plugin).build();
        commandManager.register(commandMetaRejoin, QueueCommand.createRejoinCommand(server));

        CommandMeta commandMetaQueueStatus = commandManager.metaBuilder("queuestatus").plugin(plugin).build();
        commandManager.register(commandMetaQueueStatus, QueueCommand.createStatusCommand(server));

        server.getScheduler().buildTask(plugin, () -> updateOtherServerStatus(server)).repeat(4, TimeUnit.SECONDS).schedule();

    }

    public static GameQueue getQueue(queueTypes type) {
        for (GameQueue q : queues) {
            if (q.type.equals(type)) {
                return q;
            }
        }
        return null;
    }

    public static boolean isInAnyQueue(Player p) {
        for (GameQueue q : queues) {
            if (q.players.contains(p)) {
                return true;
            }
        }
        return false;
    }

    public static void notifyQueueLeave(Player p) {
        ByteArrayDataOutput out = ByteStreams.newDataOutput();
        out.writeUTF("queue");
        out.writeUTF("leave");
        if(p.getCurrentServer().isPresent()) p.getCurrentServer().get().sendPluginMessage(Velocity_plugin.CRYSTAL_CHANNEL, out.toByteArray());
    }

    public static void removeFromAllQueues(Player p) {
        for (GameQueue q : queues) {
            q.removePlayerToQueue(p);
        }
        notifyQueueLeave(p);
    }

    @Subscribe
    public void onPluginMessageFromBackend(PluginMessageEvent event) {
        event.setResult(PluginMessageEvent.ForwardResult.handled());
        if (!(event.getSource() instanceof ServerConnection backend)) {
            return;
        }
        ByteArrayDataInput in = ByteStreams.newDataInput(event.getData());
        String message = in.readUTF();
        //Velocity_plugin.logger.info("queue message");
        if (message.contains("start_game")) {
            boolean litestrike = QueueSystem.isLitestrikeBackend(backend.getServer());
            Set<UUID> roster = litestrike ? QueueSystem.readRoster(in) : Set.of();
            for (GameQueue q : queues) {
                for (GameServer s : q.servers) {
                    if (!s.server.equals(backend.getServer())) {
                        continue;
                    }
                    if (QueueSystem.isLitestrikeQueue(s.type)) {
                        // litestrike servers can host multiple games; busy state is handled by the dispatch lock,
                        // and rejoin tracking uses the exact roster sent by the backend
                        s.playersInGame.addAll(roster);
                        for (Player p : s.server.getPlayersConnected()) {
                            if (roster.contains(p.getUniqueId())) {
                                QueueSystem.removeFromAllQueues(p);
                            }
                        }
                    } else {
                        s.isGoing = true;
                        s.playersInGame.clear();
                        for (Player p : s.server.getPlayersConnected()) {
                            QueueSystem.removeFromAllQueues(p);
                            s.playersInGame.add(p.getUniqueId());
                        }
                    }
                }
            }
            if (litestrike) {
                // a player can only be in one active game; clear stale rejoin entries on older servers
                for (UUID id : roster) {
                    for (GameQueue q : queues) {
                        if (!QueueSystem.isLitestrikeQueue(q.type)) {
                            continue;
                        }
                        for (GameServer s : q.servers) {
                            if (!s.server.equals(backend.getServer())) {
                                s.playersInGame.remove(id);
                            }
                        }
                    }
                }
            }
        } else if (message.contains("end_game")) {
            Set<UUID> roster = QueueSystem.readRoster(in);
            for (GameQueue q : queues) {
                if (!QueueSystem.isLitestrikeQueue(q.type)) {
                    continue;
                }
                for (GameServer s : q.servers) {
                    if (s.server.equals(backend.getServer())) {
                        s.playersInGame.removeAll(roster);
                    }
                }
            }
        }
    }

    @Subscribe
    public void onPlayerDisconnect(DisconnectEvent e) {
    }
}

class GameQueue{
    Set<Player> players = ConcurrentHashMap.newKeySet();
    List<GameServer> servers = new ArrayList<>();
    private Velocity_plugin plugin;
    ProxyServer proxyServer;
    public QueueSystem.queueTypes type;
    boolean queueTimerStarted = false;
    int timer = 15;
    public Component name;
    int needed;
    int max;
    boolean needsEvenTeams;
    public boolean open = true;

    // 2v2 offer for a stuck casual 4-stack: after waiting a
    // while, ask all 4 if they want to play 2v2 instead. unanimous yes starts it.
    int smallGameWait = 0;
    int smallGameVoteTimer = 0;
    int smallGameCooldown = 0;
    final Map<UUID, Boolean> smallGameVotes = new ConcurrentHashMap<>();

    public GameQueue(ProxyServer proxyServer, Velocity_plugin plugin, QueueSystem.queueTypes type, int playersNeededToStart, int playersMaxLimit,  Component visualName, boolean needsEvenTeams) {
        this.type = type;
        this.needsEvenTeams = needsEvenTeams;
        this.proxyServer = proxyServer;
        this.plugin = plugin;
        this.needed = playersNeededToStart;
        this.max = playersMaxLimit;
        this.name = visualName;
        String pool = type.toString();
        if (type == QueueSystem.queueTypes.litestrike_ranked) {
            pool = "litestrike"; //ranked shares the litestrike server pool
        }
        for (RegisteredServer rs : proxyServer.getAllServers()) {
            if (rs.getServerInfo().getName().startsWith(pool)) {
                servers.add(new GameServer(rs, type));
            }
        }
        Velocity_plugin.logger.info("[QueueSystem] Registered \"" + type + "\" queue with " + servers.size() + " server(s).");


        proxyServer.getScheduler().buildTask(plugin, () -> {
            for (GameServer s : servers) {
                s.updateServerStatus();
            }
        }).repeat(4, TimeUnit.SECONDS).schedule();

        proxyServer.getScheduler().buildTask(plugin, () -> {
            //Queue timer
            for (GameServer s : servers) {
                s.refreshLock();
            }
            players.removeIf(p -> !p.isActive());
            boolean ready = players.size() >= needed && (!needsEvenTeams || players.size() % 2 == 0);
            if (ready && !queueTimerStarted) {
                queueTimerStarted = true;
                timer = 15;
            } else if (!ready && queueTimerStarted) {
                queueTimerStarted = false;
                for (Player p : players) {
                    p.sendMessage(translatable("crystalized.generic.queue.cancelled"));
                }
            } else if (queueTimerStarted) {
                /*
                //timer.getAndDecrement();
                timer.set(new AtomicInteger(timer.get().get() - 1));
                switch (timer.get().get()) {
                    case 3,2,1 -> {
                        for (Player p : players) {
                            p.playSound()
                            //TODO I would play a sound here but velocity doesn't support playing sounds for some reason - Callum
                        }
                    }
                    case 0 -> {
                        sendAllPlayersToServer(type);
                    }
                }
                 */
                timer--;
                for (Player p : players) {
                    p.sendActionBar(translatable("crystalized.generic.queue.for").append(name).append(text(" (" + players.size() + "/" + needed + "), ").append(translatable("crystalized.generic.queue.teleporting")).append(text(timer))));
                }
                if (timer == 0) {
                    if (sendAllPlayersToServer(type)) {
                        queueTimerStarted = false;
                        timer = 15;
                    } else {
                        // no server available; keep the countdown running and retry in 15s
                        timer = 15;
                    }
                }
            } else {
                timer = 15;
                for (Player p : players) {
                    List<Component> translatableList = new ArrayList<>();
                    translatableList.add(name);
                    translatableList.add(text(players.size()));
                    translatableList.add(text(needed));
                    p.sendActionBar(translatable("crystalized.generic.queue.actionbar", translatableList));
                }
            }
            tickSmallGameVote();


        }).repeat(1, TimeUnit.SECONDS).schedule();
    }

    boolean hasAvailableServer() {
        for (GameServer s : servers) {
            s.refreshLock();
            if (s.available.equals(QueueSystem.ServerStatus.ONLINE_AVAILABLE)) {
                return true;
            }
        }
        return false;
    }

    private void resetSmallGameVote() {
        smallGameWait = 0;
        smallGameVoteTimer = 0;
        smallGameVotes.clear();
    }

    private void tickSmallGameVote() {
        if (type != QueueSystem.queueTypes.litestrike) {
            return;
        }
        if (smallGameCooldown > 0) {
            smallGameCooldown--;
        }
        // drop votes of players who left through any path (leave, kick, sweep,
        // disconnect) so a rejoiner never inherits a stale vote
        smallGameVotes.keySet().removeIf(
                uuid -> players.stream().noneMatch(p -> p.getUniqueId().equals(uuid)));
        if (queueTimerStarted || players.size() != 4) {
            resetSmallGameVote();
            return;
        }
        if (smallGameVoteTimer > 0) {
            boolean anyNo = false;
            boolean allYes = true;
            for (Player p : players) {
                Boolean vote = smallGameVotes.get(p.getUniqueId());
                if (Boolean.FALSE.equals(vote)) {
                    anyNo = true;
                }
                if (!Boolean.TRUE.equals(vote)) {
                    allYes = false;
                }
            }
            if (anyNo) {
                failSmallGameVote();
                return;
            }
            if (allYes) {
                sendAllPlayersToServer(type);
                resetSmallGameVote();
                smallGameCooldown = 60;
                return;
            }
            smallGameVoteTimer--;
            if (smallGameVoteTimer == 10) {
                for (Player p : players) {
                    showVoteTitle(p);
                }
            }
            if (smallGameVoteTimer <= 0) {
                failSmallGameVote();
            }
            return;
        }
        if (smallGameCooldown > 0) {
            return;
        }
        smallGameWait++;
        if (smallGameWait >= 60 && hasAvailableServer()) {
            smallGameVoteTimer = 20;
            smallGameVotes.clear();
            for (Player p : players) {
                Component yes = translatable("crystalized.generic.yes").color(NamedTextColor.GREEN)
                        .clickEvent(ClickEvent.runCommand("/queue vote yes"));
                Component no = translatable("crystalized.generic.no").color(NamedTextColor.RED)
                        .clickEvent(ClickEvent.runCommand("/queue vote no"));
                p.sendMessage(translatable("crystalized.generic.queue.smallgame.ask").append(text(" "))
                        .append(yes).append(text(" ")).append(no));
                showVoteTitle(p);
            }
        }
    }

    private void showVoteTitle(Player p) {
        p.showTitle(Title.title(
                text("Play a 2v2?"),
                text("Vote in chat now"),
                Title.Times.times(Duration.ofMillis(250), Duration.ofSeconds(3), Duration.ofMillis(500))));
    }

    private void failSmallGameVote() {
        for (Player p : players) {
            p.sendMessage(translatable("crystalized.generic.queue.smallgame.failed").color(NamedTextColor.RED));
        }
        resetSmallGameVote();
        smallGameCooldown = 60;
    }

    public void addPlayerToQueue(Player p) {
        if (!open) {
            p.sendMessage(text("The ").append(name).append(text(" queue is currently closed.")));
            return;
        }
        if (players.size() == max) {
            p.sendMessage(translatable("crystalized.generic.queue.full", List.of(name)));
        } else {
            players.add(p);
            p.sendMessage(translatable("crystalized.generic.queue.queued_for").append(name));
            ByteArrayDataOutput out = ByteStreams.newDataOutput();
            out.writeUTF("queue");
            out.writeUTF("enter");
            if(p.getCurrentServer().isPresent()) p.getCurrentServer().get().sendPluginMessage(Velocity_plugin.CRYSTAL_CHANNEL, out.toByteArray());
        }
    }

    public void removePlayerToQueue(Player p) {
        if (players.remove(p)) {
            p.sendMessage(translatable("crystalized.generic.queue.left", List.of(name)));
            p.sendActionBar(text("")); //To instantly remove the actionbar instead of minecraft fading the text away
        }
    }

    public boolean sendAllPlayersToServer(QueueSystem.queueTypes type) {
        List<GameServer> templist = new ArrayList<>(servers);
        Collections.shuffle(templist);

        for (GameServer target : templist) {
            target.refreshLock();
            if (!target.available.equals(QueueSystem.ServerStatus.ONLINE_AVAILABLE)) {
                continue;
            }
            if (QueueSystem.isLitestrikeQueue(type)) {
                QueueSystem.lockLitestrikeServer(target.server, QueueSystem.LITESTRIKE_LOCK_MILLIS);
            }
            List<Player> sent = new ArrayList<>(players);
            players.removeAll(sent);
            for (Player p : sent) {
                QueueSystem.lastGameQueue.put(p.getUniqueId(), type);
                QueueSystem.notifyQueueLeave(p);
            }
            CompletableFuture<ConnectionRequestBuilder.Result> future = null;
            for (Player p : sent) {
                CompletableFuture<ConnectionRequestBuilder.Result> connectFuture =
                        p.createConnectionRequest(target.server).connect();
                if (future == null) future = connectFuture;
            }
            sendAdditionalMessage(target, type, future);
            return true;
        }

        Velocity_plugin.logger.error("Queing failed no servers available");
        Component retryMessage = translatable("crystalized.generic.queue.unavailable").color(NamedTextColor.RED)
                .append(name)
                .append(translatable("crystalized.generic.queue.try_again").color(NamedTextColor.RED))
                .append(text(" Check /queuestatus for server status.").color(NamedTextColor.GRAY));
        for (Player p : players) {
            p.sendMessage(retryMessage);
        }
        return false;
    }

    public void sendAdditionalMessage(GameServer s, QueueSystem.queueTypes type, CompletableFuture<ConnectionRequestBuilder.Result> future){
        if(future == null) return;
        future.whenComplete((result, error) -> {
            if (error != null || result == null || !result.isSuccessful()) {
                return;
            }
            ByteArrayDataOutput out = ByteStreams.newDataOutput();
            if(type != QueueSystem.queueTypes.litestrike && type != QueueSystem.queueTypes.litestrike_ranked){
                return;
            }
            if(type == QueueSystem.queueTypes.litestrike) {
                out.writeUTF("ranked_off");
            }else if(type == QueueSystem.queueTypes.litestrike_ranked){
                out.writeUTF("ranked_on");
            }
            s.server.sendPluginMessage(Velocity_plugin.CRYSTAL_CHANNEL, out.toByteArray());
        });
    }
}

class GameServer{
    RegisteredServer server;
    QueueSystem.queueTypes type;
    QueueSystem.ServerStatus available = QueueSystem.ServerStatus.OFFLINE;
    boolean isGoing = false;
    long lockedUntil = 0;
    public Set<UUID> playersInGame = ConcurrentHashMap.newKeySet(); // for rejoining

    public GameServer(RegisteredServer server, QueueSystem.queueTypes type) {
        this.type = type;
        this.server = server;
    }

    boolean isLitestrike() {
        return QueueSystem.isLitestrikeQueue(type);
    }

    long lockRemainingMillis() {
        return Math.max(0, lockedUntil - System.currentTimeMillis());
    }

    // Litestrike servers unlock themselves once the dispatch lock expires; no start_game required.
    void refreshLock() {
        if (isLitestrike() && available == QueueSystem.ServerStatus.LOCKED
                && System.currentTimeMillis() >= lockedUntil) {
            available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
        }
    }

    protected void updateServerStatus() {
        QueueSystem.ServerStatus status = available;
        server.ping().orTimeout(3, TimeUnit.SECONDS).whenComplete((ping, error) -> {
            if (error != null) {
                available = QueueSystem.ServerStatus.OFFLINE;
                isGoing = false;
                playersInGame.clear();
								if (!error.getMessage().contains("Connection refused")) {
									Velocity_plugin.logger.warn("got unknown error when pinging backend: " + error.toString());
								}
            } else {
                if (server.getPlayersConnected().isEmpty()) {
                    playersInGame.clear();
                }
                if (isLitestrike()) {
                    available = System.currentTimeMillis() < lockedUntil
                            ? QueueSystem.ServerStatus.LOCKED
                            : QueueSystem.ServerStatus.ONLINE_AVAILABLE;
                } else if (server.getPlayersConnected().isEmpty() && isGoing) {
                    available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
                    isGoing = false;
                } else if (isGoing) {
                    available = QueueSystem.ServerStatus.ONLINE_INGAME;
                } else {
                    available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
                }
            }
            if (status != available) {
                Velocity_plugin.logger.info("[QueueSystem] " + server.getServerInfo().getName() + " has changed availability from " + status + " to " + available);
            }
        });
    }
}

class QueueCommand{
    public static BrigadierCommand createBrigadierCommand(final ProxyServer proxy) {
        LiteralCommandNode<CommandSource> commandNode = BrigadierCommand.literalArgumentBuilder("queue")
                .then(BrigadierCommand.literalArgumentBuilder("enter")
                        .then(BrigadierCommand.requiredArgumentBuilder("queue_type", StringArgumentType.word())
                                .suggests((ctx, builder) -> {
                                    return AdminCommands.filteredSuggest(builder, QueueSystem.queues.stream().map(GameQueue -> GameQueue.type.toString()));
                                    }).executes(ctx -> {
                                    String argumentProvided = ctx.getArgument("queue_type", String.class);
                                    try {
                                        QueueSystem.removeFromAllQueues((Player) ctx.getSource());
                                        GameQueue q = QueueSystem.getQueue(QueueSystem.queueTypes.valueOf(argumentProvided));
                                        q.addPlayerToQueue((Player) ctx.getSource());
                                    } catch (Exception ex) {
                                        ctx.getSource().sendRichMessage("[QueueSystem] <red>Cannot add to queue, exception occurred.");
                                    }
                                    return Command.SINGLE_SUCCESS;
                                })
                        )
                )
                .then(BrigadierCommand.literalArgumentBuilder("vote")
                        .executes(ctx -> {
                            ctx.getSource().sendMessage(text("Usage: /queue vote <yes|no>").color(NamedTextColor.RED));
                            return Command.SINGLE_SUCCESS;
                        })
                        .then(BrigadierCommand.requiredArgumentBuilder("choice", StringArgumentType.word())
                                .executes(ctx -> {
                                    if (!(ctx.getSource() instanceof Player p)) {
                                        return Command.SINGLE_SUCCESS;
                                    }
                                    String choice = ctx.getArgument("choice", String.class);
                                    if (!choice.equalsIgnoreCase("yes") && !choice.equalsIgnoreCase("no")) {
                                        ctx.getSource().sendMessage(text("Usage: /queue vote <yes|no>").color(NamedTextColor.RED));
                                        return Command.SINGLE_SUCCESS;
                                    }
                                    for (GameQueue gq : QueueSystem.queues) {
                                        if (gq.players.contains(p) && gq.type == QueueSystem.queueTypes.litestrike
                                                && gq.smallGameVoteTimer > 0) {
                                            boolean yes = choice.equalsIgnoreCase("yes");
                                            gq.smallGameVotes.put(p.getUniqueId(), yes);
                                            long yesVotes = gq.smallGameVotes.values().stream().filter(Boolean.TRUE::equals).count();
                                            Component voteMessage = translatable(
                                                    "crystalized.generic.queue.smallgame.voted",
                                                    List.of(text(String.valueOf(yesVotes)), text(p.getUsername()),
                                                            translatable(yes ? "crystalized.generic.yes"
                                                                    : "crystalized.generic.no")))
                                                    .color(yes ? NamedTextColor.GREEN : NamedTextColor.RED);
                                            for (Player queued : gq.players) {
                                                queued.sendMessage(voteMessage);
                                            }
                                            return Command.SINGLE_SUCCESS;
                                        }
                                    }
                                    ctx.getSource().sendMessage(
                                            translatable("crystalized.generic.queue.smallgame.novote").color(NamedTextColor.RED));
                                    return Command.SINGLE_SUCCESS;
                                })
                        )
                )
                .build();

        return new BrigadierCommand(commandNode);
    }

    public static BrigadierCommand createUnQueueCommand(final ProxyServer proxy) {
        LiteralCommandNode<CommandSource> commandNode = BrigadierCommand.literalArgumentBuilder("unqueue").executes(ctx -> {
                    if (ctx.getSource() instanceof Player p) {
                        QueueSystem.removeFromAllQueues((Player) ctx.getSource());
                        proxy.getServer("lobby").ifPresentOrElse(
                            lobby -> p.createConnectionRequest(lobby).connect(),
                            () -> p.sendMessage(text("[QueueSystem] Lobby server not found.", NamedTextColor.RED))
                        );
                    }
                    return Command.SINGLE_SUCCESS;
                }).build();

        return new BrigadierCommand(commandNode);
    }

    public static BrigadierCommand createRejoinCommand(final ProxyServer proxy) {
        LiteralCommandNode<CommandSource> commandNode = BrigadierCommand.literalArgumentBuilder("rejoin").executes(ctx -> {
            if (ctx.getSource() instanceof Player p) {
                Optional<RegisteredServer> target = findRejoinableServer(p);
                if (target.isPresent()) {
                    p.sendMessage(translatable("crystalized.generic.queue.rejoin"));
                    p.createConnectionRequest(target.get()).connect();
                    return Command.SINGLE_SUCCESS;
                }
                for (GameQueue gq : QueueSystem.queues) {
                    for (GameServer gs : gq.servers) {
                        if (gs.playersInGame.contains(p.getUniqueId())) {
                            p.sendMessage(translatable("crystalized.generic.queue.rejoin.supported").color(NamedTextColor.RED));
                            return Command.SINGLE_SUCCESS;
                        }
                    }
                }
                p.sendMessage(translatable("crystalized.generic.queue.rejoin.fail").color(NamedTextColor.RED));
            }
            return Command.SINGLE_SUCCESS;
        }).build();

        return new BrigadierCommand(commandNode);
    }

    public static Optional<RegisteredServer> findRejoinableServer(Player p) {
        for (GameQueue gq : QueueSystem.queues) {
            for (GameServer gs : gq.servers) {
                if (gs.playersInGame.contains(p.getUniqueId())
                        && (gs.type.equals(QueueSystem.queueTypes.litestrike) || gs.type.equals(QueueSystem.queueTypes.litestrike_ranked))) {
                    return Optional.of(gs.server);
                }
            }
        }
        return Optional.empty();
    }

    public static BrigadierCommand createStatusCommand(final ProxyServer proxy) {
        LiteralCommandNode<CommandSource> commandNode = BrigadierCommand.literalArgumentBuilder("queuestatus")
                .requires(src -> true)
                .executes(ctx -> {
                    for (Component line : formatQueueStatus(proxy)) {
                        ctx.getSource().sendMessage(line);
                    }
                    return Command.SINGLE_SUCCESS;
                }).build();

        return new BrigadierCommand(commandNode);
    }

    static List<Component> formatQueueStatus(ProxyServer proxy) {
        List<Component> lines = new ArrayList<>();
        lines.add(text("-------------").color(NamedTextColor.GOLD));
        lines.add(text("Queue system status:").color(NamedTextColor.AQUA));

        // Litestrike + ranked share one server pool: show together as one category
        GameQueue litestrike = QueueSystem.getQueue(QueueSystem.queueTypes.litestrike);
        GameQueue ranked = QueueSystem.getQueue(QueueSystem.queueTypes.litestrike_ranked);
        lines.add(text("  ").append(litestrike.name).append(text(":")));
        lines.add(text("    " + litestrike.players.size() + " queued casual, " + ranked.players.size()
                + " queued ranked (" + litestrike.needed + " needed / " + litestrike.max + " max)"));
        for (GameServer s : litestrike.servers) {
            lines.add(serverStatusLine(s));
        }

        for (GameQueue q : QueueSystem.queues) {
            if (q.type == QueueSystem.queueTypes.litestrike || q.type == QueueSystem.queueTypes.litestrike_ranked) {
                continue; // shown together above
            }
            lines.add(queueLine(q));
            for (GameServer s : q.servers) {
                lines.add(serverStatusLine(s));
            }
        }

        lines.add(text("  Other servers:").color(NamedTextColor.AQUA));
        for (RegisteredServer rs : proxy.getAllServers()) {
            if (QueueSystem.queues.stream().anyMatch(q -> q.servers.stream().anyMatch(gs -> gs.server.equals(rs)))) {
                continue;
            }
            lines.add(otherServerStatusLine(rs));
        }
        lines.add(text("-------------").color(NamedTextColor.GOLD));
        return lines;
    }

    private static Component queueLine(GameQueue q) {
        return text("  ").append(q.name)
                .append(text(" - " + q.players.size() + " queued (" + q.needed + " needed / " + q.max + " max)"));
    }

    private static Component serverStatusLine(GameServer s) {
        s.refreshLock();
        String name = s.server.getServerInfo().getName();
        int cut = name.indexOf('_');
        String shortName = cut < 0 ? name : name.substring(cut + 1);
        NamedTextColor color = NamedTextColor.RED;
        String status = "offline";
        if (s.available == QueueSystem.ServerStatus.ONLINE_AVAILABLE) {
            color = NamedTextColor.GREEN;
            status = "available (" + s.server.getPlayersConnected().size() + " players)";
        } else if (s.available == QueueSystem.ServerStatus.ONLINE_INGAME) {
            color = NamedTextColor.GOLD;
            status = "in game (" + s.server.getPlayersConnected().size() + " players)";
        } else if (s.available == QueueSystem.ServerStatus.LOCKED) {
            color = NamedTextColor.YELLOW;
            long seconds = (s.lockRemainingMillis() + 999) / 1000;
            status = "locked (" + seconds + "s left, " + s.server.getPlayersConnected().size() + " players)";
        }
        return text("    ").append(text(shortName, NamedTextColor.WHITE))
                .append(text(": ", NamedTextColor.WHITE)).append(text(status, color));
    }

    private static Component otherServerStatusLine(RegisteredServer rs) {
        Component line = text("    ").append(text(rs.getServerInfo().getName(), NamedTextColor.WHITE))
                .append(text(": " + rs.getPlayersConnected().size() + " players"));
        QueueSystem.ServerStatus status = QueueSystem.otherServerStatus.get(rs.getServerInfo().getName());
        if (status == null) {
            return line;
        }
        boolean online = status == QueueSystem.ServerStatus.ONLINE_AVAILABLE;
        return line.append(text(online ? " (online)" : " (offline)",
                online ? NamedTextColor.GREEN : NamedTextColor.RED));
    }
}
