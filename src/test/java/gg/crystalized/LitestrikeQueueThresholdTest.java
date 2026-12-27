package gg.crystalized;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.velocitypowered.api.command.BrigadierCommand;
import com.velocitypowered.api.command.CommandManager;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

class LitestrikeQueueThresholdTest {
	ProxyServer proxy;
	FakeScheduler scheduler;

	@BeforeEach
	void setup() {
		QueueSystem.queues.clear();
		QueueSystem.lastGameQueue.clear();
		Velocity_plugin.logger = Mocks.mock(Logger.class);
		scheduler = new FakeScheduler();
		proxy = Mocks.mock(ProxyServer.class,
				Map.of("getAllServers", List.of(), "getScheduler", scheduler, "getCommandManager",
						Mocks.mock(CommandManager.class)));
		new QueueSystem(proxy, null);
	}

	Player player() {
		ConnectionRequestBuilder.Result result = Mocks.mock(ConnectionRequestBuilder.Result.class,
				Map.of("isSuccessful", true));
		ConnectionRequestBuilder builder = Mocks.mock(ConnectionRequestBuilder.class,
				Map.of("connect", CompletableFuture.completedFuture(result)));
		return Mocks.mock(Player.class, Map.of("getUniqueId", UUID.randomUUID(), "isActive", true,
				"getCurrentServer", Optional.empty(), "createConnectionRequest", builder));
	}

	void add(GameQueue queue, int count) {
		for (int i = 0; i < count; i++) {
			queue.addPlayerToQueue(player());
		}
	}

	void tick(int seconds) {
		for (int i = 0; i < seconds; i++) {
			for (Runnable task : scheduler.repeatTasks(1, TimeUnit.SECONDS)) {
				task.run();
			}
		}
	}

	GameQueue queueWithBackend(QueueSystem.queueTypes type) {
		GameQueue queue = QueueSystem.getQueue(type);
		GameServer backend = new GameServer(Mocks.mock(RegisteredServer.class), type);
		backend.available = QueueSystem.ServerStatus.ONLINE_AVAILABLE;
		queue.servers.add(backend);
		return queue;
	}

	@Test
	void casualStartsAtFour() {
		GameQueue casual = queueWithBackend(QueueSystem.queueTypes.litestrike);
		add(casual, 3);
		tick(1);
		assertFalse(casual.queueTimerStarted);

		add(casual, 1);
		tick(1);
		assertTrue(casual.queueTimerStarted);

		tick(15);
		assertTrue(casual.players.isEmpty());
	}

	@Test
	void casualOddCountDoesNotStart() {
		GameQueue casual = queueWithBackend(QueueSystem.queueTypes.litestrike);
		add(casual, 5);
		tick(20);
		assertFalse(casual.queueTimerStarted);
		assertEquals(5, casual.players.size());
	}

	@Test
	void rankedStillNeedsSix() {
		GameQueue ranked = queueWithBackend(QueueSystem.queueTypes.litestrike_ranked);
		add(ranked, 5);
		tick(20);
		assertFalse(ranked.queueTimerStarted);
		assertEquals(5, ranked.players.size());

		add(ranked, 1);
		tick(1);
		assertTrue(ranked.queueTimerStarted);

		tick(15);
		assertTrue(ranked.players.isEmpty());
	}

	@Test
	void voteSubcommandRemoved() {
		BrigadierCommand command = QueueCommand.createBrigadierCommand(proxy);
		assertNull(command.getNode().getChild("vote"));
		assertNotNull(command.getNode().getChild("enter"));
	}
}
