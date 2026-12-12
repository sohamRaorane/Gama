package com.meshpay.ingestion.repository;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies Day 14's real PostgreSQL uniqueness and transaction guarantees. */
@Testcontainers(disabledWithoutDocker = true)
class IngestionOutboxPostgresTest {

    private static final String DATABASE = "ingestion_db";
    private static final String USERNAME = "meshpay";
    private static final String PASSWORD = "meshpay-test";

    @Container
    private static final GenericContainer<?> postgres = new GenericContainer<>(
            DockerImageName.parse("postgres:18"))
            .withEnv("POSTGRES_DB", DATABASE)
            .withEnv("POSTGRES_USER", USERNAME)
            .withEnv("POSTGRES_PASSWORD", PASSWORD)
            .withExposedPorts(5432);

    private static String jdbcUrl;

    @BeforeAll
    static void migrateSchema() {
        jdbcUrl = "jdbc:postgresql://" + postgres.getHost() + ":"
                + postgres.getMappedPort(5432) + "/" + DATABASE;
        Flyway.configure()
                .dataSource(jdbcUrl, USERNAME, PASSWORD)
                .locations("classpath:db/migration")
                .load()
                .migrate();
    }

    @Test
    void shouldRejectDuplicatePacketHashAtDatabaseLevel() throws Exception {
        String packetHash = "a4f5c8d9e0b1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7";
        insertPacket(packetHash);

        SQLException ex = assertThrows(SQLException.class, () -> insertPacket(packetHash));

        assertEquals("23505", ex.getSQLState());
        assertTrue(ex.getMessage().contains("uq_packets_packet_hash"));
    }

    @Test
    void shouldRollbackPacketAndOutboxTogether() throws Exception {
        UUID packetId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String packetHash = "b5f6d9e0a1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e8";

        try (Connection connection = openConnection()) {
            connection.setAutoCommit(false);
            insertPacket(connection, packetHash, packetId);
            insertOutboxEvent(connection, eventId, packetId);
            connection.rollback();
        }

        assertEquals(0, countByPacketHash(packetHash));
        assertEquals(0, countOutboxEvent(eventId));
    }

    private static void insertPacket(String packetHash) throws SQLException {
        try (Connection connection = openConnection()) {
            insertPacket(connection, packetHash, UUID.randomUUID());
        }
    }

    private static void insertPacket(Connection connection, String packetHash, UUID packetId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO packets (
                    id, packet_id, packet_hash, encrypted_payload, bridge_id, type, status, timestamp
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, packetId);
            statement.setString(3, packetHash);
            statement.setString(4, "encrypted-test-payload");
            statement.setString(5, "bridge-test");
            statement.setString(6, "PAYMENT");
            statement.setString(7, "PENDING");
            statement.setString(8, "2026-12-12T12:00:00Z");
            statement.executeUpdate();
        }
    }

    private static void insertOutboxEvent(Connection connection, UUID eventId, UUID packetId)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO outbox_events (event_id, event_type, topic, aggregate_id, payload)
                VALUES (?, ?, ?, ?, ?)
                """)) {
            statement.setObject(1, eventId);
            statement.setString(2, "PaymentCreated");
            statement.setString(3, "payment.created");
            statement.setObject(4, packetId);
            statement.setString(5, "{}");
            statement.executeUpdate();
        }
    }

    private static int countByPacketHash(String packetHash) throws SQLException {
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM packets WHERE packet_hash = ?")) {
            statement.setString(1, packetHash);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    private static int countOutboxEvent(UUID eventId) throws SQLException {
        try (Connection connection = openConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM outbox_events WHERE event_id = ?")) {
            statement.setObject(1, eventId);
            try (ResultSet results = statement.executeQuery()) {
                results.next();
                return results.getInt(1);
            }
        }
    }

    private static Connection openConnection() throws SQLException {
        return DriverManager.getConnection(jdbcUrl, USERNAME, PASSWORD);
    }
}
