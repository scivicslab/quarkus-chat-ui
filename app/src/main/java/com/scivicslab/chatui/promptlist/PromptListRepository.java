package com.scivicslab.chatui.promptlist;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scivicslab.chatui.core.actor.WorkflowList;
import com.scivicslab.chatui.core.actor.WorkflowStep;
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
 * {@code iolog} (OneH2PerPortAndPromptListSaveLoad_261215_oo01). The column {@code prompts} holds the steps as JSON
 * (WorkflowRowsWithActionsAndSuccessTarget_261215_oo01); a list saved before steps had actions holds strings, which are
 * read as steps that send them. Each call takes a connection of its own from the pool,
 * and a save is one {@code MERGE}, so concurrent callers need nothing more from this class.
 */
@ApplicationScoped
public class PromptListRepository {

    private static final ObjectMapper JSON = new ObjectMapper();
    /**
     * One saved list in the listing.
     *
     * @param name      the list's name
     * @param count     how many steps it has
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

    /** @return the steps of the list, or empty when the project has no list of that name */
    public Optional<List<WorkflowStep>> read(String project, String name) {
        return readList(project, name).map(WorkflowList::steps);
    }

    /**
     * @return the list, or empty when the project has no list of that name. A list saved with the values it asks for
     *         is kept as an object of {@code params} and {@code steps}; one without, as the steps alone
     *         (WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01).
     */
    public Optional<WorkflowList> readList(String project, String name) {
        try (Connection c = dataSource.getConnection();
             PreparedStatement p = c.prepareStatement(
                     "SELECT prompts FROM prompt_list WHERE project = ? AND name = ?")) {
            p.setString(1, project);
            p.setString(2, name);
            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) return Optional.empty();
                Object kept = JSON.readValue(r.getString(1), Object.class);
                Object params = kept instanceof java.util.Map<?, ?> m ? m.get("params") : null;
                List<?> items = kept instanceof java.util.Map<?, ?> m ? (List<?>) m.get("steps") : (List<?>) kept;
                List<WorkflowStep> rows = new ArrayList<>();
                for (int i = 0; i < items.size(); i++) rows.add(PromptListYaml.rowOf(items.get(i), i + 1));
                return Optional.of(new WorkflowList(WorkflowList.paramsOf(params), rows));
            }
        } catch (SQLException | JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Saves the steps under the name, replacing a list of the same name in the project. */
    public void save(String project, String name, List<WorkflowStep> rows) {
        saveList(project, name, WorkflowList.of(rows));
    }

    /** Saves the list under the name, replacing a list of the same name in the project. */
    public void saveList(String project, String name, WorkflowList list) {
        List<WorkflowStep> rows = list.steps();
        try (Connection c = dataSource.getConnection();
             PreparedStatement p = c.prepareStatement("MERGE INTO prompt_list (project, name, prompts, prompt_count, "
                     + "updated_at) KEY (project, name) VALUES (?, ?, ?, ?, ?)")) {
            p.setString(1, project);
            p.setString(2, name);
            p.setString(3, JSON.writeValueAsString(list.params().isEmpty()
                    ? rows.stream().map(WorkflowStep::toMap).toList() : list.toMap()));
            p.setInt(4, rows.size());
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
