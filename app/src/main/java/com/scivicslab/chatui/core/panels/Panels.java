package com.scivicslab.chatui.core.panels;

import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.pojoactor.action.CallableByActionName;
import com.scivicslab.pojoactor.core.ActorClosedException;
import com.scivicslab.turingworkflow.workflow.ActorSystemAware;
import com.scivicslab.turingworkflow.workflow.DynamicActorLoaderActor;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.jar.JarFile;
import java.util.logging.Logger;

/**
 * The screens of the right pane that are read from jars, and can be replaced while the process runs
 * ({@code ReloadablePanels_261227_oo01}).
 *
 * <p>A panel is one jar and one actor. The jar's manifest names the actor's class in
 * {@value #ACTOR_ATTRIBUTE}; the actor answers three actions, {@code describe}, {@code page} and {@code query}.
 * Reading a jar again puts the actor of the new version in the place of the old one under the same name, so
 * nothing that calls it has to change.</p>
 *
 * <p>Which jars can be read is settled at start-up by {@code chat-ui.panels}, as it is for every other plugin
 * ({@code ProviderAndToolPlugins_260912_oo01}): {@link #reload} takes a panel's name, never a path.</p>
 *
 * <p>Owned by the actor {@value #ACTOR}, so two reloads never run at once.</p>
 */
public class Panels {

    private static final Logger LOG = Logger.getLogger(Panels.class.getName());

    /** The name of the actor that owns this object; a panel's actor is its child. */
    public static final String ACTOR = "panels";

    /** The attribute of a panel jar's manifest that names the class of the panel's actor. */
    public static final String ACTOR_ATTRIBUTE = "Panel-Actor";

    private final IIActorSystem system;
    private final DynamicActorLoaderActor loader;
    private final Map<String, Panel> panels = new LinkedHashMap<>();

    /**
     * @param system     the actor system the panels' actors are made in
     * @param configured {@code chat-ui.panels}: entries {@code <name>=<path of the jar>}; one that is not of
     *                   that form is left out with a warning
     */
    public Panels(IIActorSystem system, List<String> configured) {
        this.system = system;
        this.loader = new DynamicActorLoaderActor(system);
        for (String entry : configured) {
            int eq = entry.indexOf('=');
            String name = eq < 0 ? "" : entry.substring(0, eq).strip();
            String jar = entry.substring(eq + 1).strip();
            if (!name.matches("[a-z0-9][a-z0-9-]*") || jar.isEmpty()) {
                LOG.warning("chat-ui.panels: ignored '" + entry + "': an entry is <name>=<path of the jar>");
                continue;
            }
            panels.put(name, new Panel(name, name, "", Path.of(jar).toAbsolutePath().normalize().toString(), "", ""));
        }
    }

    /** @return the name of the actor of one panel */
    public static String actorName(String panel) {
        return ACTOR + "." + panel;
    }

    /** Reads every configured jar. One that cannot be read leaves its reason in {@link #list}. */
    public void loadAll() {
        List.copyOf(panels.keySet()).forEach(this::reload);
    }

    /** @return the configured panels, in the order they were configured */
    public List<Panel> list() {
        return new ArrayList<>(panels.values());
    }

    /**
     * Reads the panel's jar as it is now and uses it from here on. When that fails the version in use, if there is
     * one, goes on answering.
     *
     * @param name a configured panel
     * @return the panel as it is afterwards, or {@code null} when no panel has that name
     */
    public Panel reload(String name) {
        Panel before = panels.get(name);
        if (before == null) return null;
        Panel after;
        try {
            after = read(before);
            LOG.info("Panel " + name + ": reading " + after.jar() + " of " + after.jarTime());
        } catch (Exception | LinkageError e) {
            after = before.failed(e.getMessage() == null ? e.toString() : e.getMessage());
            LOG.warning("Panel " + name + ": " + after.error());
        }
        panels.put(name, after);
        return after;
    }

    private Panel read(Panel panel) throws IOException {
        Path jar = Path.of(panel.jar());
        if (!Files.isRegularFile(jar)) throw new IOException("no such file: " + jar);
        String jarTime = LocalDateTime.ofInstant(Files.getLastModifiedTime(jar).toInstant(), ZoneId.systemDefault())
                .truncatedTo(ChronoUnit.SECONDS).toString().replace('T', ' ');
        String actorClass = actorClassOf(jar);
        tryOut(jar, actorClass);
        need(loader.callByActionName("reloadJar", new JSONArray().put(jar.toString()).toString()));
        String actor = actorName(panel.name());
        if (system.getIIActor(actor) == null) {
            need(loader.callByActionName("createChild", new JSONArray().put(ACTOR).put(actor).put(actorClass).toString()));
        }
        JSONObject said = new JSONObject(need(call(system, panel.name(), "describe", "")));
        return new Panel(panel.name(), said.getString("title"), said.optString("description"), panel.jar(), jarTime, "");
    }

    /**
     * Makes the jar's actor once in a class loader of its own and asks it {@code describe} and {@code page}, before
     * {@code reloadJar} puts it in the place of the version in use: once that is done there is no way back. The actor
     * made here is in no actor system, and neither it nor its classes outlive this method.
     *
     * @throws IOException with the reason, when the class cannot be made or one of the two actions does not succeed
     */
    private void tryOut(Path jar, String actorClass) throws IOException {
        // A copy, so that the configured path is never held open.
        Path copy = Files.createTempFile("panel-try-", ".jar");
        try {
            Files.copy(jar, copy, StandardCopyOption.REPLACE_EXISTING);
            try (URLClassLoader classes = new URLClassLoader(new URL[]{copy.toUri().toURL()},
                    DynamicActorLoaderActor.class.getClassLoader())) {
                Object actor = classes.loadClass(actorClass).getDeclaredConstructor().newInstance();
                if (!(actor instanceof CallableByActionName callable)) {
                    throw new IOException(actorClass + " does not implement CallableByActionName");
                }
                if (actor instanceof ActorSystemAware aware) aware.setActorSystem(system);
                new JSONObject(need(callable.callByActionName("describe", ""))).getString("title");
                need(callable.callByActionName("page", ""));
            }
        } catch (IOException e) {
            throw e;
        } catch (Exception | LinkageError e) {
            Throwable cause = e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
            throw new IOException("the new version does not work: " + cause, e);
        } finally {
            Files.deleteIfExists(copy);
        }
    }

    private static String actorClassOf(Path jar) throws IOException {
        try (JarFile file = new JarFile(jar.toFile())) {
            String name = file.getManifest() == null ? null
                    : file.getManifest().getMainAttributes().getValue(ACTOR_ATTRIBUTE);
            if (name == null) throw new IOException(jar + ": its manifest has no " + ACTOR_ATTRIBUTE);
            return name.strip();
        }
    }

    private static String need(ActionResult result) throws IOException {
        if (!result.isSuccess()) throw new IOException(result.getResult());
        return result.getResult();
    }

    /**
     * Calls one action of a panel's actor, through its mailbox: a version being replaced finishes the calls it has.
     * Safe from any thread; it does not go through the actor that owns this object, so a long query of one panel
     * holds up neither a reload nor another panel.
     *
     * @param system the actor system the panel is in
     * @param panel  the panel's name
     * @param action {@code describe}, {@code page} or {@code query}
     * @param arg    the action's argument
     * @return what the action answered; false with the reason when there is no such panel or the call failed
     */
    public static ActionResult call(IIActorSystem system, String panel, String action, String arg) {
        for (int attempt = 0; ; attempt++) {
            IIActorRef<?> actor = system.getIIActor(actorName(panel));
            if (actor == null) return new ActionResult(false, "no version of the panel '" + panel + "' is in use");
            try {
                return actor.ask(o -> actor.callByActionName(action, arg)).join();
            } catch (ActorClosedException | CompletionException e) {
                Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
                // Replaced between the lookup and the call: the name now leads to the new version.
                if (cause instanceof ActorClosedException && attempt == 0) continue;
                return new ActionResult(false, panel + "." + action + ": " + cause);
            }
        }
    }
}
