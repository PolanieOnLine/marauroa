package marauroa.server.game.db;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.Properties;
import java.util.UUID;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import marauroa.server.db.DBTransaction;
import marauroa.server.db.JDBCSQLHelper;
import marauroa.server.db.UpdateScript;
import marauroa.server.db.adapter.H2DatabaseAdapter;
import marauroa.server.game.rp.GameEvent;

/** Real JDBC coverage using a private, in-memory database for each test. */
public class GameEventDAOTest {

	private static final Timestamp TIMESTAMP = Timestamp.valueOf("2026-12-05 12:34:56");
	private LocalTransaction transaction;
	private final GameEventDAO dao = new GameEventDAO();

	private static class LocalTransaction extends DBTransaction {
		LocalTransaction(Properties properties) {
			super(new H2DatabaseAdapter(properties));
			setThread(Thread.currentThread());
		}

		void commitWork() throws SQLException {
			super.commit();
		}

		void rollbackWork() throws SQLException {
			super.rollback();
		}

		void closeConnection() {
			super.close();
		}
	}

	@Before
	public void createIsolatedDatabase() {
		Properties properties = new Properties();
		properties.setProperty("jdbc_url", "jdbc:h2:mem:game_event_support_" + UUID.randomUUID());
		properties.setProperty("jdbc_class", "org.h2.Driver");
		transaction = new LocalTransaction(properties);
		assertTrue(new JDBCSQLHelper(transaction).runDBScript("marauroa/server/marauroa_init.sql"));
	}

	@After
	public void closeIsolatedDatabase() throws SQLException {
		if (transaction != null) {
			try {
				transaction.rollbackWork();
			} finally {
				transaction.closeConnection();
			}
		}
	}

	@Test
	public void freshSchemaIncludesSupportMessages() throws SQLException {
		assertTrue(transaction.doesTableExist("gameEventSupportMessages"));
		assertEquals(255, transaction.getColumnLength("gameEvents", "param2"));
	}

	@Test
	public void updateAddsSupportMessagesWithoutChangingLegacyRows() throws SQLException {
		transaction.execute("DROP TABLE IF EXISTS gameEventSupportMessages", null);
		transaction.execute("INSERT INTO gameEvents(source, event, param1, param2)"
				+ " VALUES('old-player', 'support', 'admin', 'legacy preview')", null);
		int legacyId = transaction.getLastInsertId("gameEvents", "id");
		new UpdateScript().update(transaction);
		new UpdateScript().update(transaction);
		assertTrue(transaction.doesTableExist("gameEventSupportMessages"));
		assertEquals(255, transaction.getColumnLength("gameEvents", "param2"));
		try (ResultSet result = transaction.query("SELECT param2 FROM gameEvents WHERE id=" + legacyId, null)) {
			assertTrue(result.next());
			assertEquals("legacy preview", result.getString(1));
		}
		assertEquals(0, count("gameEventSupportMessages"));
	}

	@Test
	public void singleSupportWritesUntruncatedUnicodeForBothEventTypes() throws SQLException {
		String body = longBody();
		dao.addGameEvent(transaction, TIMESTAMP, "player", "support", "admin", body, "tail");
		dao.addGameEvent(transaction, TIMESTAMP, "admin", "supportanswer", "player", body, "reply");
		transaction.commitWork();
		try (ResultSet result = joinedEvents()) {
			assertEvent(result, "support", "admin", body + " tail ");
			assertEvent(result, "supportanswer", "player", body + " reply ");
			assertFalse(result.next());
		}
	}

	@Test
	public void mixedBatchPreservesOrderAndAssociatesDuplicateTimestampsById() throws SQLException {
		String body = longBody();
		dao.addGameEvents(transaction, Arrays.asList(
				new GameEvent("player", "chat", TIMESTAMP, "other", body),
				new GameEvent("player", "support", TIMESTAMP, "admin", body + "first"),
				new GameEvent("player", "support", TIMESTAMP, "admin", body + "second"),
				new GameEvent("player", "move", TIMESTAMP, "other", body),
				new GameEvent("admin", "supportanswer", TIMESTAMP, "player", body + "answer"),
				new GameEvent("player", "chat", TIMESTAMP, "other", body)));
		transaction.commitWork();
		try (ResultSet result = joinedEvents()) {
			assertOrdinaryEvent(result, "chat", body);
			assertEvent(result, "support", "admin", body + "first ");
			int firstSupportId = result.getInt("id");
			assertEvent(result, "support", "admin", body + "second ");
			assertTrue(result.getInt("id") > firstSupportId);
			assertOrdinaryEvent(result, "move", body);
			assertEvent(result, "supportanswer", "player", body + "answer ");
			assertOrdinaryEvent(result, "chat", body);
			assertFalse(result.next());
		}
		assertEquals(3, count("gameEventSupportMessages"));
	}

	@Test
	public void ordinarySingleEventStillUsesLegacyLimitWithoutCompanionRow() throws SQLException {
		String body = longBody();
		dao.addGameEvent(transaction, TIMESTAMP, "player", "chat", "other", body);
		try (ResultSet result = joinedEvents()) {
			assertOrdinaryEvent(result, "chat", body);
			assertFalse(result.next());
		}
		assertEquals(0, count("gameEventSupportMessages"));
	}

	@Test
	public void rollbackRemovesBothSupportRows() throws SQLException {
		transaction.commitWork();
		dao.addGameEvent(transaction, TIMESTAMP, "player", "support", "admin", longBody());
		assertEquals(1, count("gameEvents"));
		assertEquals(1, count("gameEventSupportMessages"));
		transaction.rollbackWork();
		assertEquals(0, count("gameEvents"));
		assertEquals(0, count("gameEventSupportMessages"));
	}

	@Test
	public void failedCompanionInsertCanRollbackEntireBatch() throws SQLException {
		transaction.execute("ALTER TABLE gameEventSupportMessages ADD CONSTRAINT short_message CHECK (LENGTH(message) < 10)", null);
		transaction.commitWork();
		try {
			dao.addGameEvents(transaction, Arrays.asList(
					new GameEvent("player", "chat", TIMESTAMP, "other", "before"),
					new GameEvent("player", "support", TIMESTAMP, "admin", longBody()),
					new GameEvent("player", "chat", TIMESTAMP, "other", "after")));
			fail("Companion insertion failure must reach the transaction owner");
		} catch (SQLException expected) {
			transaction.rollbackWork();
		}
		assertEquals(0, count("gameEvents"));
		assertEquals(0, count("gameEventSupportMessages"));
	}

	@Test
	public void deletingGameEventCascadesToFullMessage() throws SQLException {
		dao.addGameEvent(transaction, TIMESTAMP, "player", "support", "admin", longBody());
		assertEquals(1, count("gameEventSupportMessages"));
		transaction.execute("DELETE FROM gameEvents", null);
		assertEquals(0, count("gameEventSupportMessages"));
	}

	@Test
	public void identicalSupportEventsAtSameTimestampEachHaveTheirOwnMessage() throws SQLException {
		GameEvent event = new GameEvent("player", "support", TIMESTAMP, "admin", longBody());
		dao.addGameEvents(transaction, Arrays.asList(event, event));
		try (ResultSet result = joinedEvents()) {
			assertEvent(result, "support", "admin", longBody() + " ");
			int firstId = result.getInt("id");
			assertEvent(result, "support", "admin", longBody() + " ");
			assertTrue(result.getInt("id") > firstId);
			assertFalse(result.next());
		}
		assertEquals(2, count("gameEventSupportMessages"));
	}

	@Test
	public void shortAndEmptySupportBodiesAreStoredAsFullMessages() throws SQLException {
		String body = "'quoted' \\path\n\u017c\ud83d\ude03";
		dao.addGameEvents(transaction, Arrays.asList(
				new GameEvent("player", "support", TIMESTAMP, "admin", body),
				new GameEvent("admin", "supportanswer", TIMESTAMP, "player")));
		try (ResultSet result = joinedEvents()) {
			assertTrue(result.next());
			assertEquals(body + " ", result.getString("message"));
			assertTrue(result.next());
			assertEquals("", result.getString("message"));
			assertFalse(result.next());
		}
	}

	@Test
	public void failedSingleCompanionInsertCanRollbackLegacyRow() throws SQLException {
		transaction.execute("ALTER TABLE gameEventSupportMessages ADD CONSTRAINT short_message CHECK (LENGTH(message) < 10)", null);
		transaction.commitWork();
		try {
			dao.addGameEvent(transaction, TIMESTAMP, "player", "support", "admin", longBody());
			fail("Companion insertion failure must reach the transaction owner");
		} catch (SQLException expected) {
			transaction.rollbackWork();
		}
		assertEquals(0, count("gameEvents"));
		assertEquals(0, count("gameEventSupportMessages"));
	}

	private int count(String table) throws SQLException {
		return transaction.querySingleCellInt("SELECT COUNT(*) FROM " + table, null);
	}

	private ResultSet joinedEvents() throws SQLException {
		return transaction.query("SELECT e.id, e.event, e.param1, e.param2, e.timedate, m.message"
				+ " FROM gameEvents e LEFT JOIN gameEventSupportMessages m ON m.event_id=e.id ORDER BY e.id", null);
	}

	private void assertEvent(ResultSet result, String event, String recipient, String message) throws SQLException {
		assertTrue("Missing " + event + " row", result.next());
		assertEquals(event, result.getString("event"));
		assertEquals(recipient, result.getString("param1"));
		assertEquals(TIMESTAMP, result.getTimestamp("timedate"));
		assertEquals(message.substring(0, 255), result.getString("param2"));
		assertEquals(message, result.getString("message"));
	}

	private void assertOrdinaryEvent(ResultSet result, String event, String body) throws SQLException {
		assertTrue("Missing " + event + " row", result.next());
		assertEquals(event, result.getString("event"));
		assertEquals(body.substring(0, 255), result.getString("param2"));
		assertEquals(null, result.getString("message"));
	}

	private String longBody() {
		StringBuilder body = new StringBuilder();
		for (int i = 0; i < 80; i++) {
			body.append("Za\u017c\u00f3\u0142\u0107 g\u0119\u015bl\u0105 ja\u017a\u0144 \u2014 \ud83d\ude03 \u4e2d\u6587\n");
		}
		return body.append("'quoted' \\path\nend").toString();
	}
}
