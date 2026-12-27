package com.scivicslab.chatui.core.panels;

import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Screens read from jars, compiled here, and replaced while the actor system runs ({@code ReloadablePanels_261227_oo01}). */
class PanelsTest {

    @TempDir
    Path dir;

    private IIActorSystem system;

    @BeforeEach
    void setUp() {
        system = new IIActorSystem("panels-test");
    }

    @AfterEach
    void tearDown() {
        system.terminate();
    }

    @Test
    void aConfiguredJarIsListedAndAnswers() throws Exception {
        Path jar = dir.resolve("hello.jar");
        writeJar(jar, "screens.Hello", screen("one"));
        Panels panels = started("hello=" + jar);

        Panel hello = panels.list().get(0);
        assertEquals("", hello.error());
        assertEquals("hello", hello.name());
        assertEquals("Title one", hello.title());
        assertEquals("About one", hello.description());
        assertFalse(hello.jarTime().isEmpty());
        assertEquals("<p>one</p>", answer("page", ""));
        assertEquals("one was asked {\"a\":1}", answer("query", "{\"a\":1}"));
        assertEquals(Panels.ACTOR, system.getIIActor("panels.hello").getParentName());
    }

    @Test
    void aNewVersionOfTheJarIsUsedAfterReload() throws Exception {
        Path jar = dir.resolve("hello.jar");
        writeJar(jar, "screens.Hello", screen("one"));
        Panels panels = started("hello=" + jar);
        writeJar(jar, "screens.Hello", screen("two"));
        assertEquals("<p>one</p>", answer("page", ""), "a new file alone changes nothing");

        Panel after = panels.reload("hello");

        assertEquals("", after.error());
        assertEquals("Title two", after.title());
        assertEquals(after, panels.list().get(0));
        assertEquals("<p>two</p>", answer("page", ""));
    }

    @Test
    void aBrokenJarLeavesTheVersionInUse() throws Exception {
        Path jar = dir.resolve("hello.jar");
        writeJar(jar, "screens.Hello", screen("one"));
        Panels panels = started("hello=" + jar);
        String jarTime = panels.list().get(0).jarTime();

        Files.writeString(jar, "not a jar");
        Panel broken = panels.reload("hello");

        assertFalse(broken.error().isEmpty());
        assertEquals("Title one", broken.title());
        assertEquals(jarTime, broken.jarTime());
        assertEquals("<p>one</p>", answer("page", ""));

        writeJar(jar, "screens.Hello", screen("three"));
        assertEquals("", panels.reload("hello").error());
        assertEquals("<p>three</p>", answer("page", ""));
    }

    @Test
    void aVersionWhoseDescribeThrowsIsNotTakenIntoUse() throws Exception {
        assertVersionOneStays("screens.Hello",
                screen("two").replace("return new ActionResult", "if (action.equals(\"describe\")) "
                        + "throw new IllegalStateException(\"describe is broken\");\n        return new ActionResult"),
                "describe is broken");
    }

    @Test
    void aVersionWhosePageFailsIsNotTakenIntoUse() throws Exception {
        assertVersionOneStays("screens.Hello",
                screen("two").replace("return new ActionResult", "if (action.equals(\"page\")) "
                        + "return new ActionResult(false, \"page is broken\");\n        return new ActionResult"),
                "page is broken");
    }

    @Test
    void aVersionWithoutTheClassItsManifestNamesIsNotTakenIntoUse() throws Exception {
        assertVersionOneStays("screens.Missing", screen("two"), "screens.Missing");
    }

    /** Reloads a jar that cannot work and expects the reason, with the version read before still answering. */
    private void assertVersionOneStays(String actorClass, String source, String reason) throws Exception {
        Path jar = dir.resolve("hello.jar");
        writeJar(jar, "screens.Hello", screen("one"));
        Panels panels = started("hello=" + jar);
        String jarTime = panels.list().get(0).jarTime();

        writeJar(jar, actorClass, source);
        Panel after = panels.reload("hello");

        assertTrue(after.error().contains(reason), after.error());
        assertEquals("Title one", after.title());
        assertEquals(jarTime, after.jarTime());
        assertEquals("<p>one</p>", answer("page", ""));
    }

    @Test
    void aJarThatIsNotThereAtTheStartCanBeReadLater() throws Exception {
        Path jar = dir.resolve("hello.jar");
        Panels panels = started("hello=" + jar);

        Panel missing = panels.list().get(0);
        assertTrue(missing.error().contains("no such file"), missing.error());
        assertEquals("", missing.jarTime());
        assertEquals("hello", missing.title(), "listed under its name, so that Reload can be pressed");
        assertFalse(Panels.call(system, "hello", "page", "").isSuccess());

        writeJar(jar, "screens.Hello", screen("one"));
        assertEquals("", panels.reload("hello").error());
        assertEquals("<p>one</p>", answer("page", ""));
    }

    @Test
    void aJarWhoseManifestNamesNoActorSaysSo() throws Exception {
        Path jar = dir.resolve("hello.jar");
        writeJar(jar, null, screen("one"));

        String error = started("hello=" + jar).list().get(0).error();

        assertTrue(error.contains(Panels.ACTOR_ATTRIBUTE), error);
    }

    @Test
    void onlyConfiguredPanelsCanBeRead() {
        Panels panels = started("no-path", "Not/A/Name=/tmp/x.jar");

        assertEquals(List.of(), panels.list());
        assertNull(panels.reload("/tmp/x.jar"));
    }

    private Panels started(String... configured) {
        Panels panels = new Panels(system, List.of(configured));
        system.addIIActor(new PanelsIIAR(panels, system));
        panels.loadAll();
        return panels;
    }

    private String answer(String action, String arg) {
        ActionResult result = Panels.call(system, "hello", action, arg);
        assertTrue(result.isSuccess(), result.getResult());
        return result.getResult();
    }

    private static String screen(String version) {
        return """
                package screens;
                import com.scivicslab.pojoactor.action.*;
                public class Hello implements CallableByActionName {
                    public ActionResult callByActionName(String action, String arg) {
                        return new ActionResult(true, switch (action) {
                            case "describe" -> "{\\"title\\":\\"Title %1$s\\",\\"description\\":\\"About %1$s\\"}";
                            case "page" -> "<p>%1$s</p>";
                            default -> "%1$s was asked " + arg;
                        });
                    }
                }
                """.formatted(version);
    }

    private void writeJar(Path jar, String actorClass, String source) throws Exception {
        Path work = Files.createTempDirectory(dir, "build");
        Path classes = Files.createDirectories(work.resolve("classes"));
        Path file = work.resolve("Hello.java");
        Files.writeString(file, source);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-cp", System.getProperty("java.class.path"), "-d", classes.toString(), file.toString()));
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (actorClass != null) manifest.getMainAttributes().putValue(Panels.ACTOR_ATTRIBUTE, actorClass);
        try (OutputStream out = Files.newOutputStream(jar); JarOutputStream jarOut = new JarOutputStream(out, manifest);
                Stream<Path> files = Files.walk(classes)) {
            for (Path each : files.filter(Files::isRegularFile).toList()) {
                jarOut.putNextEntry(new JarEntry(classes.relativize(each).toString()));
                jarOut.write(Files.readAllBytes(each));
                jarOut.closeEntry();
            }
        }
    }
}
