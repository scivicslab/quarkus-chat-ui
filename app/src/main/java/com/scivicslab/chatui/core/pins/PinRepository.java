package com.scivicslab.chatui.core.pins;

import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;

/**
 * The bubbles pinned to the right pane, kept per conversation in the instance's one H2 file through the datasource
 * {@code iolog} ({@code PinnedBubbles_261227_oo01}). The text is copied here: the I/O-log rows it came from can be
 * deleted, and the pin must stay readable.
 */
@ApplicationScoped
public class PinRepository {

    /**
     * @param turnId   the turn the bubble belongs to
     * @param role     {@code question} or {@code answer}
     * @param content  the bubble's text, as Markdown source
     * @param saidAt   when it was said, in milliseconds since the epoch; {@code null} when not known
     * @param pinnedAt when it was pinned, in milliseconds since the epoch
     */
    public record Pin(String turnId, String role, String content, Long saidAt, long pinnedAt) {}

    private final javax.sql.DataSource dataSource;

    @Inject
    public PinRepository(@DataSource("iolog") javax.sql.DataSource dataSource) {
        this.dataSource = dataSource;
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS pinned_bubble (conversation VARCHAR(255) NOT NULL, "
                    + "turn_id VARCHAR(255) NOT NULL, bubble_role VARCHAR(16) NOT NULL, content CLOB NOT NULL, "
                    + "said_at BIGINT, pinned_at BIGINT NOT NULL, PRIMARY KEY (conversation, turn_id, bubble_role))");
        } catch (SQLException e) {
            throw new IllegalStateException("cannot create the pinned_bubble table", e);
        }
    }

    /** @return the conversation's pins, in the order they were pinned */
    public List<Pin> list(String conversation) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT turn_id, bubble_role, content, said_at, pinned_at "
                     + "FROM pinned_bubble WHERE conversation = ? ORDER BY pinned_at, turn_id, bubble_role")) {
            ps.setString(1, conversation);
            try (ResultSet rs = ps.executeQuery()) {
                List<Pin> pins = new ArrayList<>();
                while (rs.next()) {
                    long at = rs.getLong(4);
                    Long saidAt = rs.wasNull() ? null : at;
                    pins.add(new Pin(rs.getString(1), rs.getString(2), rs.getString(3), saidAt, rs.getLong(5)));
                }
                return pins;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cannot read the pins of " + conversation, e);
        }
    }

    /** Saves a pin, replacing the one with the same conversation, turn and role. */
    public void save(String conversation, String turnId, String role, String content, Long saidAt) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("MERGE INTO pinned_bubble "
                     + "(conversation, turn_id, bubble_role, content, said_at, pinned_at) "
                     + "KEY (conversation, turn_id, bubble_role) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, conversation);
            ps.setString(2, turnId);
            ps.setString(3, role);
            ps.setString(4, content);
            if (saidAt == null) ps.setNull(5, Types.BIGINT);
            else ps.setLong(5, saidAt);
            ps.setLong(6, System.currentTimeMillis());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot save a pin of " + conversation, e);
        }
    }

    public void delete(String conversation, String turnId, String role) {
        update("DELETE FROM pinned_bubble WHERE conversation = ? AND turn_id = ? AND bubble_role = ?",
                conversation, turnId, role);
    }

    public void deleteConversation(String conversation) {
        update("DELETE FROM pinned_bubble WHERE conversation = ?", conversation);
    }

    private void update(String sql, String... values) {
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) ps.setString(i + 1, values[i]);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("cannot delete pins of " + values[0], e);
        }
    }
}
