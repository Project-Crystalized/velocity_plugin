package gg.crystalized;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.google.common.io.ByteArrayDataOutput;
import com.google.common.io.ByteStreams;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelMessageSource;
import com.velocitypowered.api.proxy.server.RegisteredServer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

class LitestrikeLockTest {
	ProxyServer proxy;
	FakeScheduler scheduler;
	QueueSystem queueSystem;

	@BeforeEach
	void setup() {
		QueueSystem.queues.clear();
		QueueSystem.lastGameQueue.clear();
		Velocity_plugin.logger = Mocks.mock(Logger.class);
		scheduler = new FakeScheduler();
		proxy = Mocks.mock(ProxyServer.class,
				Map.of("getAllServers", List.of(), "getScheduler", scheduler, "getCommandManager",
						Mocks.mock(CommandManager.class), "getServer", Optional.empty()));
		queueSystem = new QueueSystem(proxy, null);
	}

	Player connectablePlayer() {
		ConnectionRequestBuilder.Result result = Mocks.mock(ConnectionRequestBuilder.Result.class,
				Map.of("isSuccessful", true));
		ConnectionRequestBuilder builder = Mocks.mock(ConnectionRequestBuilder.class,
				Map.of("connect", CompletableFuture.completedFuture(result)));
		return Mocks.mock(Player.class, Map.of("getUniqueId", UUID.randomUUID(), "isActive", true,
				"getCurrentServer", Optional.empty(), "createConnectionRequest", builder));
	}

	Player recordingPlayer(List<Object[]> calls) {
		return Mocks.recording(Player.class, calls, Map.of("getUniqueId", UUID.randomUUID(), "isActive", true,
				"getCurrentServer", Optional.empty()));
	}

	void tick(int seconds) {
		for (int i = 0; i < seconds; i++) {
			for (Runnable task : scheduler.repeatTasks(1, TimeUnit.SECONDS)) {
				task.run();
			}
		}
	}

	@Test
	void dispatchLocksServerInBothLitestrikeQueues() {
		RegisteredServer rs = Mocks.mock(RegisteredServer.class);
		GameServer casual = new GameServer(rs, QueueSystem.queueTypes.litestrike);
		GameServer ranked = new GameServer(rs, QueueSystem.queueTypes.litestrike_ranked);
		casual.available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
		ranked.available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
		GameQueue casualQueue = QueueSystem.getQueue(QueueSystem.queueTypes.litestrike);
		GameQueue rankedQueue = QueueSystem.getQueue(QueueSystem.queueTypes.litestrike_ranked);
		casualQueue.servers.add(casual);
		rankedQueue.servers.add(ranked);

		casualQueue.players.add(connectablePlayer());
		assertTrue(casualQueue.sendAllPlayersToServer(QueueSystem.queueTypes.litestrike));

		assertEquals(QueueSystem.ServerStatus.LOCKED, casual.available);
		assertEquals(QueueSystem.ServerStatus.LOCKED, ranked.available);
		assertTrue(casual.lockRemainingMillis() > 0);
	}

	@Test
	void lockExpiresWithoutStartGame() {
		GameServer backend = new GameServer(Mocks.mock(RegisteredServer.class),
				QueueSystem.queueTypes.litestrike);
		backend.available = QueueSystem.ServerStatus.LOCKED;
		backend.lockedUntil = System.currentTimeMillis() - 1;
		backend.refreshLock();
		assertEquals(QueueSystem.ServerStatus.ONLINE_AVAILABLE, backend.available);
	}

	@Test
	void nonLitestrikeServerIsNotLocked() {
		GameServer backend = new GameServer(Mocks.mock(RegisteredServer.class),
				QueueSystem.queueTypes.knockoff);
		backend.available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
		GameQueue queue = QueueSystem.getQueue(QueueSystem.queueTypes.knockoff);
		queue.servers.add(backend);
		queue.players.add(connectablePlayer());
		assertTrue(queue.sendAllPlayersToServer(QueueSystem.queueTypes.knockoff));
		assertEquals(QueueSystem.ServerStatus.ONLINE_AVAILABLE, backend.available);
	}

	@Test
	void noServerAvailableKeepsPlayersAndNotifies() {
		GameQueue queue = QueueSystem.getQueue(QueueSystem.queueTypes.knockoff);
		List<List<Object[]>> inboxes = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			List<Object[]> calls = new ArrayList<>();
			Player p = recordingPlayer(calls);
			inboxes.add(calls);
			queue.addPlayerToQueue(p);
		}
		for (List<Object[]> calls : inboxes) {
			calls.clear();
		}

		assertFalse(queue.sendAllPlayersToServer(QueueSystem.queueTypes.knockoff));
		assertEquals(3, queue.players.size());
		for (List<Object[]> calls : inboxes) {
			assertTrue(calls.stream().anyMatch(c -> c[0].equals("sendMessage")));
		}
	}

	@Test
	void failedDispatchKeepsCountdownRunning() {
		GameQueue queue = QueueSystem.getQueue(QueueSystem.queueTypes.knockoff);
		for (int i = 0; i < 3; i++) {
			queue.addPlayerToQueue(recordingPlayer(new ArrayList<>()));
		}
		tick(16);
		assertEquals(3, queue.players.size());
		assertTrue(queue.queueTimerStarted);
		assertEquals(15, queue.timer);
	}

	@Test
	void litestrikeStartGameTracksRosterAndEndGameRemovesIt() {
		List<Player> connected = new ArrayList<>();
		RegisteredServer rs = Mocks.mock(RegisteredServer.class, Map.of("getPlayersConnected", connected));
		GameServer backend = new GameServer(rs, QueueSystem.queueTypes.litestrike);
		backend.available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
		QueueSystem.getQueue(QueueSystem.queueTypes.litestrike).servers.add(backend);
		Player first = connectablePlayer();
		Player second = connectablePlayer();

		connected.add(first);
		sendGameMessage("start_game", List.of(first.getUniqueId(), second.getUniqueId()), rs);

		assertFalse(backend.isGoing);
		assertEquals(QueueSystem.ServerStatus.ONLINE_AVAILABLE, backend.available);
		assertTrue(backend.playersInGame.contains(first.getUniqueId()));
		assertTrue(backend.playersInGame.contains(second.getUniqueId()));

		sendGameMessage("end_game", List.of(first.getUniqueId(), second.getUniqueId()), rs);
		assertTrue(backend.playersInGame.isEmpty());
	}

	@Test
	void endGameOnlyRemovesThatGamesRoster() {
		List<Player> connected = new ArrayList<>();
		RegisteredServer rs = Mocks.mock(RegisteredServer.class, Map.of("getPlayersConnected", connected));
		GameServer backend = new GameServer(rs, QueueSystem.queueTypes.litestrike);
		backend.available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
		QueueSystem.getQueue(QueueSystem.queueTypes.litestrike).servers.add(backend);
		UUID firstGame = UUID.randomUUID();
		UUID secondGame = UUID.randomUUID();

		sendGameMessage("start_game", List.of(firstGame), rs);
		sendGameMessage("start_game", List.of(secondGame), rs);
		sendGameMessage("end_game", List.of(firstGame), rs);

		assertFalse(backend.playersInGame.contains(firstGame));
		assertTrue(backend.playersInGame.contains(secondGame));
	}

	@Test
	void startingGameElsewhereClearsOldRejoinEntry() {
		RegisteredServer oldServer = Mocks.mock(RegisteredServer.class);
		RegisteredServer newServer = Mocks.mock(RegisteredServer.class, Map.of("getPlayersConnected", List.of()));
		GameServer oldBackend = new GameServer(oldServer, QueueSystem.queueTypes.litestrike);
		GameServer newBackend = new GameServer(newServer, QueueSystem.queueTypes.litestrike);
		GameQueue queue = QueueSystem.getQueue(QueueSystem.queueTypes.litestrike);
		queue.servers.add(oldBackend);
		queue.servers.add(newBackend);
		UUID player = UUID.randomUUID();
		oldBackend.playersInGame.add(player);

		sendGameMessage("start_game", List.of(player), newServer);

		assertFalse(oldBackend.playersInGame.contains(player));
		assertTrue(newBackend.playersInGame.contains(player));
	}

	private void sendGameMessage(String message, List<UUID> roster, RegisteredServer rs) {
		ByteArrayDataOutput out = ByteStreams.newDataOutput();
		out.writeUTF(message);
		out.writeUTF(String.join(",", roster.stream().map(UUID::toString).toList()));
		ServerConnection connection = Mocks.mock(ServerConnection.class, Map.of("getServer", rs));
		queueSystem.onPluginMessageFromBackend(new PluginMessageEvent((ChannelMessageSource) connection, connection,
				Velocity_plugin.CRYSTAL_CHANNEL, out.toByteArray()));
	}
}
