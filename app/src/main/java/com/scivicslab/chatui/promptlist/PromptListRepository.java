package com.scivicslab.chatui.promptlist;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.agroal.DataSource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Named prompt lists of the Workflow tab, saved per project in the instance's one H2 file through the datasource
 * {@code iolog} (OneH2PerPortAndPromptListSaveLoad_261215_oo01). Each call takes a connection of its own from the pool,
 * and a save is one {@code MERGE}, so concurrent callers need nothing more from this class.
 */
@ApplicationScoped
public class PromptListRepository {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<String>> STRINGS = new TypeReference<>() {
    };

    /**
     * One saved list in the listing.
     *
     * @param name      the list's name
     * @param count     how many prompts it has
     * @param updatedAt when it was last saved, in milliseconds since the epoch
     */
    public record Entry(String name, int count, long updatedAt) {
    }

    private final javax.sql.DataSource dataSource;

    @Inject
    public PromptListRepository(@DataSource("iolog") javax.sql.DataSource dataSource) {
        this.dataSource = dataSource;
        try (Connection c = dataSource.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS prompt_list (project VARCHAR(255) NOT NULL, "
                    + "name VARCHAR(255) NOT NULL, prompts CLOB NOT NULL, prompt_count INT NOT NULL, "
                    + "updated_at BIGINT NOT NULL, PRIMARY KEY (project, name))");
        } catch (SQLException e) {
            throw new IllegalStateException("The prompt_list table could not be created", e);
        }
    }

    /** @return the project's lists, by name */
    public List<Entry> list(String project) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement p = c.prepareStatement(
                     "SELECT name, prompt_count, updated_at FROM prompt_list WHERE project = ? ORDER BY name")) {
            p.setString(1, project);
            List<Entry> out = new ArrayList<>();
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) out.add(new Entry(r.getString(1), r.getInt(2), r.getLong(3)));
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the prompts of the list, or empty when the project has no list of that name */
    public Optional<List<String>> read(String project, String name) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement p = c.prepareStatement(
                     "SELECT prompts FROM prompt_list WHERE project = ? AND name = ?")) {
            p.setString(1, project);
            p.setString(2, name);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return Optional.empty();
                return Optional.of(JSON.readValue(r.getString(1), STRINGS));
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Saves the list under the name, replacing a list of the same name in the project. */
    public void save(String project, String name, List<String> prompts) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement p = c.prepareStatement("MERGE INTO prompt_list (project, name, prompts, prompt_count, "
                     + "updated_at) KEY (project, name) VALUES (?, ?, ?, ?, ?)")) {
            p.setString(1, project);
            p.setString(2, name);
            p.setString(3, JSON.writeValueAsString(prompts));
            p.setInt(4, prompts.size());
            p.setLong(5, System.currentTimeMillis());
            p.executeUpdate();
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return whether there was such a list to delete */
    public boolean delete(String project, String name) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement p = c.prepareStatement("DELETE FROM prompt_list WHERE project = ? AND name = ?")) {
            p.setString(1, project);
            p.setString(2, name);
            return p.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
