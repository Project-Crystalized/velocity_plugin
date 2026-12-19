package gg.crystalized;

import com.google.common.io.ByteArrayDataInput;
import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.google.inject.Inject;
import com.velocitypowered.api.command.*;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.command.CommandExecuteEvent;
import com.velocitypowered.api.event.command.CommandExecuteEvent.CommandResult;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.proxy.ConsoleCommandSource;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;

import net.kyori.adventure.text.Component;
import static net.kyori.adventure.text.Component.text;
import static net.kyori.adventure.text.Component.translatable;
import static net.kyori.adventure.text.format.NamedTextColor.RED;
import static net.kyori.adventure.text.format.NamedTextColor.YELLOW;

import net.kyori.adventure.text.format.NamedTextColor;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;

@Plugin(id = "crystalized_plugin", name = "crystalized_plugin", version = "0.1.0-SNAPSHOT", url = "https://crystalized.cc", description = "plugin for crystalized mc server", authors = { "crystalized_team" })
public class Velocity_plugin {

	public final ProxyServer server;
	public static Logger logger;
	final static boolean CLOSED_BETA = true;
    public static QueueSystem queueSystem;
	public static BanCommand ban_command;
	public static UnbanCommand unban_command;
	public PartySystem party_system;
	public FriendSystem friend_system;
	private static ArrayList<UUID> newPlayers = new ArrayList<>();

	public static final MinecraftChannelIdentifier CRYSTAL_CHANNEL = MinecraftChannelIdentifier.from("crystalized:main");
	public static final MinecraftChannelIdentifier CRYSTALIZED_ESSENTIALS = MinecraftChannelIdentifier.from("crystalized:essentials");


	@Inject
	public Velocity_plugin(ProxyServer server, Logger logger) {
		this.server = server;
		Velocity_plugin.logger = logger;
	}

	@Subscribe
	public void onCommand(CommandExecuteEvent e) {
		if (e.getCommand().startsWith("server")) {
			if (e.getCommandSource() instanceof Player) {
				if (!(is_admin((Player) e.getCommandSource()))) {
					e.setResult(CommandResult.denied());
				}
			} else {
				e.setResult(CommandResult.denied());
			}
		}
	}

	@Subscribe
	public void onDisconnect(DisconnectEvent e) {
		party_system.remove_player(e.getPlayer());
		Friend.allFriends.remove(Friend.getFriendObject(e.getPlayer()));
		AdminCommands.forgetDmPartner(e.getPlayer().getUniqueId());
		Databases.setOnline(e.getPlayer(), false);
	}

	@Subscribe
	public void onProxyInitialization(ProxyInitializeEvent event) {
		server.getChannelRegistrar().register(CRYSTAL_CHANNEL);
		server.getChannelRegistrar().register(CRYSTALIZED_ESSENTIALS);
		server.getChannelRegistrar().register(SetRankedCommand.LS_CHANNEL);

		server.getEventManager().register(this, new ChatRelay(this, server));
		server.getEventManager().register(this, new TabListRelay(this, server));

		this.party_system = new PartySystem(server, this);
		this.friend_system = new FriendSystem(server, this);

		CommandManager commandManager = server.getCommandManager();

		CommandMeta commandMetahub = commandManager.metaBuilder("hub").aliases("l", "lobby").plugin(this).build();
		commandManager.register(commandMetahub, AdminCommands.createHubCommand(server));

		CommandMeta commandMetaban = commandManager.metaBuilder("ban").plugin(this).build();
		ban_command = new BanCommand(server);
		commandManager.register(commandMetaban, ban_command);

		CommandMeta commandMetaunban = commandManager.metaBuilder("unban").plugin(this).build();
		unban_command = new UnbanCommand(server);
		commandManager.register(commandMetaunban, unban_command);

		CommandMeta commandMetaBroadcast = commandManager.metaBuilder("broadcast").plugin(this).build();
		commandManager.register(commandMetaBroadcast, AdminCommands.createBroadcastCommand(server));

		CommandMeta commandMetaMsg = commandManager.metaBuilder("msg").plugin(this).build();
		commandManager.register(commandMetaMsg, AdminCommands.createMsgCommand(server));

		CommandMeta commandMetaReply = commandManager.metaBuilder("r").aliases("reply").plugin(this).build();
		commandManager.register(commandMetaReply, AdminCommands.createReplyCommand(server));

		CommandMeta commandMetaSetRanked = commandManager.metaBuilder("ls_set_ranked").plugin(this).build();
		commandManager.register(commandMetaSetRanked, new SetRankedCommand(server));

		CommandMeta commandMetaKeygen = commandManager.metaBuilder("keygen").plugin(this).build();
		commandManager.register(commandMetaKeygen, new KeyGenCommand());

		CommandMeta commandMetaKey = commandManager.metaBuilder("key").plugin(this).build();
		commandManager.register(commandMetaKey, new KeyCommand());

		CommandMeta commandMetaSend = commandManager.metaBuilder("send").plugin(this).build();
		commandManager.register(commandMetaSend, AdminCommands.createSendCommand(server));

		CommandMeta commandMetaRankedQueue = commandManager.metaBuilder("rankedqueue").plugin(this).build();
		commandManager.register(commandMetaRankedQueue, AdminCommands.createRankedQueueCommand(server));

		CommandMeta commandMetaPlayerinfo = commandManager.metaBuilder("playerinfo").plugin(this).build();
		commandManager.register(commandMetaPlayerinfo, AdminCommands.createPlayerinfoCommand(server, this));

        queueSystem = new QueueSystem(server, this); //new version
        server.getEventManager().register(this, queueSystem);
	}

	@Subscribe
	public void onPreConnect(PreLoginEvent e) {
		if(CLOSED_BETA && !Databases.isPlayerInDatabase(e.getUniqueId())) {
		 newPlayers.add(e.getUniqueId());
		}
		if (ban_command.isBanned(e.getUniqueId())) {
			e.setResult(PreLoginEvent.PreLoginComponentResult.denied(
                    text("You've been banned for ").color(RED)
                            .append(text(BanCommand.getBannedFor(e.getUniqueId())).color(RED)).append(text("\n").color(RED))
                            .append(text("You will be unbanned in: ").color(RED)).append(text(BanCommand.getBannedUntil(e.getUniqueId())).color(RED))
            ));
			newPlayers.remove(e.getUniqueId());
		}
	}

	static boolean isYggdrasil(Player p) {
		InetSocketAddress remote = p.getRemoteAddress();
		if (remote == null) return false;
		InetAddress addr = remote.getAddress();
		// Yggdrasil uses IPv6 addresses from 200::/7
		return addr instanceof Inet6Address && (addr.getAddress()[0] & 0xfe) == 0x02;
	}

	private static boolean onLobby(Player p) {
		return p.getCurrentServer()
				.map(c -> c.getServer().getServerInfo().getName().equals("lobby"))
				.orElse(false);
	}

	@Subscribe
	public void onPostConnect(ServerPostConnectEvent e){
		syncQueueState(e.getPlayer());
		if (e.getPreviousServer() == null && onLobby(e.getPlayer()) && isYggdrasil(e.getPlayer())) {
			Component msg = text(e.getPlayer().getUsername() + " joined via the Yggdrasil network!")
					.color(NamedTextColor.AQUA);
			for (Player p : server.getAllPlayers()) {
				if (onLobby(p)) p.sendMessage(msg);
			}
		}
		if(!newPlayers.contains(e.getPlayer().getUniqueId())) return;
		Databases.deletePlayerData(e.getPlayer());
		Databases.deleteSettings(e.getPlayer());
		Optional<RegisteredServer> s = server.getServer("limbo");
		if(s.isEmpty()) return;
		e.getPlayer().createConnectionRequest(s.get()).connect();
		newPlayers.remove(e.getPlayer().getUniqueId());
		server.getScheduler().buildTask(this, () -> {
			Optional<ServerConnection> opt = e.getPlayer().getCurrentServer();
			if(opt.isEmpty()) return;
			if(opt.get().getServer().getServerInfo().getName().contains("limbo")) {
				e.getPlayer().disconnect(Component.translatable("You have been connected to limbo for too long.").color(RED));
			}
		}).delay(5, TimeUnit.MINUTES);
	}

	private static void syncQueueState(Player p) {
		p.getCurrentServer().ifPresent(conn -> {
			if (!conn.getServer().getServerInfo().getName().equals("lobby")) {
				return;
			}
			ByteArrayDataOutput out = ByteStreams.newDataOutput();
			out.writeUTF("queue");
			out.writeUTF(QueueSystem.isInAnyQueue(p) ? "enter" : "leave");
			conn.sendPluginMessage(Velocity_plugin.CRYSTAL_CHANNEL, out.toByteArray());
		});
	}

	@Subscribe
	public void onPluginMessageFromBackend(PluginMessageEvent event) {
		if (!CRYSTAL_CHANNEL.equals(event.getIdentifier())) {
			return;
		}
		if (event.getIdentifier().equals(CRYSTALIZED_ESSENTIALS)) {
			event.getTarget().sendPluginMessage(CRYSTALIZED_ESSENTIALS, event.getData());
			return;
		}
		event.setResult(PluginMessageEvent.ForwardResult.handled());
		if (!(event.getSource() instanceof ServerConnection backend_conn)) {
			return;
		}

		ByteArrayDataInput in = ByteStreams.newDataInput(event.getData());
		String message1 = in.readUTF();
		if(message1.contains("Party")){
			String message2 = in.readUTF();
			if(message2.contains("invite")){
				String message3 = in.readUTF();
				String command = "party invite " + message3;
				server.getCommandManager().executeAsync(backend_conn.getPlayer(), command);
			}else if(message2.contains("members")){
				Party party = this.party_system.get_party_of(backend_conn.getPlayer());
				ByteArrayDataOutput out = ByteStreams.newDataOutput();
				if(party == null){
					out.writeUTF("Party");
					backend_conn.sendPluginMessage(Velocity_plugin.CRYSTAL_CHANNEL, out.toByteArray());
					return;
				}
				backend_conn.sendPluginMessage(Velocity_plugin.CRYSTAL_CHANNEL, party.update_message().toByteArray());
			}else if(message2.contains("remove")){
				String message3 = in.readUTF();
				String command = "party remove " + message3;
				server.getCommandManager().executeAsync(backend_conn.getPlayer(), command);
			}
			return;
		}

		if(message1.contains("Friend")){
			String message2 = in.readUTF();
			if(message2.contains("remove")){
				String message3 = in.readUTF();
				String command = "friend remove " + message3;
				server.getCommandManager().executeAsync(backend_conn.getPlayer(), command);
			}else if(message2.contains("add")){
				String message3 = in.readUTF();
				String command = "friend request " + message3;
				server.getCommandManager().executeAsync(backend_conn.getPlayer(), command);
			}
			return;
		}

		if(message1.contains("Online")){
			String message2 = in.readUTF();
			if(message2.equals("a")){
				ByteArrayDataOutput out = ByteStreams.newDataOutput();
				out.writeUTF("Online");
				out.writeUTF(message2);
				out.writeInt(server.getAllPlayers().size());
				backend_conn.sendPluginMessage(Velocity_plugin.CRYSTAL_CHANNEL, out.toByteArray());
				return;
			}
			int i = 0;
			if(server.getPlayer(message2).isPresent()){
				i = 1;
			}
			ByteArrayDataOutput out = ByteStreams.newDataOutput();
			out.writeUTF("Online");
			out.writeUTF(message2);
			out.writeInt(i);
			backend_conn.sendPluginMessage(Velocity_plugin.CRYSTAL_CHANNEL, out.toByteArray());
			return;
		}

		if(message1.contains("queue")){
			String message2 = in.readUTF();
			if(message2.equals("leave")){
				QueueSystem.removeFromAllQueues(backend_conn.getPlayer());
			}
		}

		if (!(message1.contains("Connect"))) {
			return;
		}

		String message2 = in.readUTF();

		String message3 = null;
		try{message3 = in.readUTF();}catch(IllegalStateException e){}
		if (message2.contains("litestrike")) {
			QueueSystem.removeFromAllQueues(backend_conn.getPlayer());
			if(message2.contains("ranked")) {
				QueueSystem.getQueue(QueueSystem.queueTypes.litestrike_ranked).addPlayerToQueue(backend_conn.getPlayer());
			}else if ("false".equals(message3)
					&& QueueSystem.lastGameQueue.get(backend_conn.getPlayer().getUniqueId()) == QueueSystem.queueTypes.litestrike_ranked) {
				// message3 "false" is only ever sent by the Requeue button (fresh queue joins send "true"),
				// so send the player back to the ranked queue they came from instead of casual.
				QueueSystem.getQueue(QueueSystem.queueTypes.litestrike_ranked).addPlayerToQueue(backend_conn.getPlayer());
			}else {
				QueueSystem.getQueue(QueueSystem.queueTypes.litestrike).addPlayerToQueue(backend_conn.getPlayer());
			}
		} else if (message2.contains("knockoff")) {
			QueueSystem.removeFromAllQueues(backend_conn.getPlayer());
            QueueSystem.getQueue(QueueSystem.queueTypes.knockoff).addPlayerToQueue(backend_conn.getPlayer());
		} else if (message2.contains("crystalblitz")) {
			QueueSystem.removeFromAllQueues(backend_conn.getPlayer());
			QueueSystem.getQueue(QueueSystem.queueTypes.crystalblitz).addPlayerToQueue(backend_conn.getPlayer());
		} else if (message2.contains("minesweeper")) {
			server.getServer("minesweeper").ifPresentOrElse(
				msserver -> backend_conn.getPlayer().createConnectionRequest(msserver).connect(),
				() -> backend_conn.getPlayer().sendMessage(text("[QueueSystem] Minesweeper server not found.", NamedTextColor.RED))
			);
		} else if (message2.contains("lobby")) {
			server.getServer("lobby").ifPresentOrElse(
				lobby -> backend_conn.getPlayer().createConnectionRequest(lobby).connect(),
				() -> backend_conn.getPlayer().sendMessage(text("[QueueSystem] Lobby server not found.", NamedTextColor.RED))
			);
		}
	}

	@Subscribe
	public void onPostLogin(PostLoginEvent e){
		Databases.updatePlayerNames(e.getPlayer());
		Databases.setOnline(e.getPlayer(), true);
		Friend.allFriends.add(new Friend(e.getPlayer()));
		if (QueueCommand.findRejoinableServer(e.getPlayer()).isPresent()) {
			Player returning = e.getPlayer();
			server.getScheduler().buildTask(this,
					() -> {
						if (returning.isActive() && QueueCommand.findRejoinableServer(returning).isPresent()) {
							returning.sendMessage(translatable("crystalized.generic.queue.rejoin.available").color(YELLOW));
						}
					}).delay(5, TimeUnit.SECONDS).schedule();
		}
		ArrayList<Object[]> list = Databases.fetchFriendsWithNames(e.getPlayer());
		if(list == null){
			return;
		}
		for(Player p : server.getAllPlayers()){
			for(Object[] o : list){
				if(Arrays.equals((byte[]) o[0], Databases.uuid_to_bytes(p))){
					p.sendMessage(text(e.getPlayer().getUsername()).append(translatable("crystalized.proxy.friends.joined")).color(YELLOW));
				}
			}
		}
	}

	public static boolean is_mod(Player p) {
		HashMap<String, Object> playerData = Databases.fetchPlayerData(p.getUniqueId());
		if(playerData.get("rank_id") != null && ((Integer)playerData.get("rank_id") == 1 || (Integer)playerData.get("rank_id") == 2)){
			return true;
		}
		if (p.getUsername().equals("cooltexture")
				|| p.getUsername().equals("LadyCat_")
				|| p.getUsername().equals("ZestyZaneee")
				|| p.getUsername().equals("___mira___")) {
			return true;
		} else {
			return false;
		}
	}

	public static boolean is_admin(Player p) {
		HashMap<String, Object> playerData = Databases.fetchPlayerData(p.getUniqueId());
		if(playerData.get("rank_id") != null && ((Integer)playerData.get("rank_id") == 1)){
			return true;
		}
		if (p.getUsername().equals("cooltexture")
				|| p.getUsername().equals("LadyCat_")
				|| p.getUsername().equals("___mira___")
				|| p.getUsername().equals("ZestyZaneee")) {
			return true;
		} else {
			return false;
		}
	}
}

class Settings{
	public static Double toDouble(Object o){
		if(o instanceof Double){
			return (Double)o;
		}
		if(!(o instanceof Integer)){
			return null;
		}
		return Double.valueOf((Integer) o);
	}

	public static boolean isAllowed(String database, Player p, Player invocer){
		boolean player;
		if(Databases.fetchSettings(p).get(database) == null){
			player = false;
		}else if(toDouble(Databases.fetchSettings(p).get(database)) == 0){
			player = false;
		}else if(toDouble(Databases.fetchSettings(p).get(database)) == 0.5 && !Databases.areFriends(p, invocer)){
			player =  false;
		}else {
			player = true;
		}

		boolean invoc;
		if(Databases.fetchSettings(invocer).get(database) == null){
			invoc = false;
		}else if(toDouble(Databases.fetchSettings(invocer).get(database)) == 0){
			invoc = false;
		}else if(toDouble(Databases.fetchSettings(invocer).get(database)) == 0.5 && !Databases.areFriends(p, invocer)){
			invoc =  false;
		}else {
			invoc = true;
		}

		return player && invoc;
	}

	public static boolean isReceiveAllowed(String database, Player p, Player invocer){
		if(Databases.fetchSettings(p).get(database) == null){
			return false;
		}
		if(toDouble(Databases.fetchSettings(p).get(database)) == 0){
			return false;
		}

		if(toDouble(Databases.fetchSettings(p).get(database)) == 0.5 && !Databases.areFriends(p, invocer)){
			return false;
		}
		return true;
	}
}
