package wv.codeclip.headless;

import wv.codeclip.io.ProjectSettings;

import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Headless entry point (HTML projects only, for now). Separate process, no Swing.
 *
 *   java -Djava.awt.headless=true -cp <classes-or-jar> wv.codeclip.html.HeadlessMain
 *        --root "D:\proj\files" --checkpoint-done
 *
 * The root is chosen by the human at launch; the AI can never change it.
 * Protocol: one command per line on stdin; every response ends with a line
 * containing only <<<CCEND>>>.
 */
public final class HeadlessMain {

    static final String END = "<<<CCEND>>>";
    private static final int MAX_BODY_CHARS = 4_000_000;

    private record Body(String text, boolean tooLarge) {
    }

    private static final String HELP = """
            CodeClip headless (HTML projects only). Every response ends with a line: <<<CCEND>>>
            The first line of a response is the status: OK, PARTIAL, ERR or CONFIRM <id>.

            Commands (one per line):
              LIST                    list project files (path<TAB>size)
              READ a.js, css/b.css    read files; comma separated; bare names work if unique
              WRITE path/file.ext     create or overwrite ONE file. The body follows,
                                      ended by a line containing only <<<CCEND>>>
              PASTE                   apply @@PATCH blocks and #@FileStart/#@FileEnd blocks.
                                      The body follows, ended by <<<CCEND>>>
              REPLY <id> yes|no       answer a CONFIRM question
              CANCEL                  discard the pending paste (nothing is written)
              QUIT

            Rules:
              - Paths are relative to the project root. No '..', no absolute paths, no hidden
                files/folders, no links.
              - Not accessible: .prtcl, .properties, buildinfo*, protocol/backup/checkpoint
                folders, script/executable file types.
              - Nothing is ever executed. There are no commands for settings, projects,
                language, protocols or checkpoints.
              - READ returns text with LF line endings; existing CRLF files keep CRLF on write.
              - @@FIND must match exactly once. If only a whitespace-tolerant match exists you
                get a CONFIRM question; nothing is written until all questions are answered.
              - A new WRITE/PASTE while a CONFIRM is pending discards the pending one.
              - The body must not contain a line that is exactly <<<CCEND>>>.
            """;

    private HeadlessMain() {
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);
        System.setOut(System.err); // stray prints must never corrupt the protocol stream

        String rootArg = null;
        boolean checkpointDone = false;
        boolean allowUnsetMode = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--root" -> {
                    if (i + 1 >= args.length) {
                        fail("--root needs a folder");
                    }
                    rootArg = args[++i];
                }
                case "--checkpoint-done" -> checkpointDone = true;
                case "--allow-unset-mode" -> allowUnsetMode = true;
                default -> fail("Unknown argument: " + args[i]);
            }
        }
        if (rootArg == null) {
            fail("Usage: HeadlessMain --root <project folder> --checkpoint-done [--allow-unset-mode]");
        }
        if (!checkpointDone) {
            fail("Refusing to start: set a checkpoint in CodeClip first, then pass --checkpoint-done.");
        }

        Path rootReal;
        try {
            rootReal = Path.of(rootArg).toRealPath();
        } catch (NoSuchFileException e) {
            fail("Root folder does not exist: " + rootArg);
            return;
        }
        if (!Files.isDirectory(rootReal)) {
            fail("Root is not a folder: " + rootReal);
        }
        if (rootReal.getNameCount() < 2) {
            fail("Root is too shallow (drive root or top-level folder): " + rootReal);
        }
        Path home = Path.of(System.getProperty("user.home")).toRealPath();
        if (home.startsWith(rootReal)) {
            fail("Root is your home folder or one of its parents: " + rootReal);
        }

        String mode = new ProjectSettings(rootReal.toFile(), null).loadProjectMode();
        if (mode == null || mode.isBlank()) {
            if (!allowUnsetMode) {
                fail("No project.mode found in " + rootReal.resolve("buildinfo.properties")
                        + ". Headless is limited to HTML mode. Use --allow-unset-mode if this is an HTML project.");
            }
        } else if (!"HTML".equalsIgnoreCase(mode.trim())) {
            fail("Project mode is " + mode + "; headless currently supports HTML only.");
        }

        System.err.println("CodeClip headless ready. root=" + rootReal);

        HeadlessEngine engine = new HeadlessEngine(new HeadlessPathGuard(rootReal));
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        send(out, HeadlessEngine.Response.ok("READY\nroot: " + rootReal + "\nmode: HTML\n\n" + HELP));

        String line;
        while ((line = in.readLine()) != null) {
            String t = line.strip();
            if (t.isEmpty()) {
                continue;
            }
            int sp = 0;
            while (sp < t.length() && !Character.isWhitespace(t.charAt(sp))) {
                sp++;
            }
            String verb = t.substring(0, sp).toUpperCase(Locale.ROOT);
            String arg = t.substring(sp).strip();

            if (verb.equals("QUIT")) {
                send(out, HeadlessEngine.Response.ok("bye"));
                break;
            }

            Body body = null;
            if (verb.equals("WRITE") || verb.equals("PASTE")) {
                body = readBody(in);
                if (body == null) {
                    send(out, HeadlessEngine.Response.err(
                            "Input ended before the closing " + END + " line. Nothing was applied."));
                    break;
                }
            }

            HeadlessEngine.Response r;
            try {
                if (body != null && body.tooLarge()) {
                    r = HeadlessEngine.Response.err("Body is too large (limit 4 MB). Nothing was applied.");
                } else {
                    r = dispatch(engine, verb, arg, body);
                }
            } catch (RuntimeException e) {
                r = HeadlessEngine.Response.err("Internal error: " + e + ". Nothing further was applied.");
            }
            send(out, r);
        }
    }

    private static HeadlessEngine.Response dispatch(HeadlessEngine engine, String verb, String arg, Body body) {
        return switch (verb) {
            case "HELP" -> HeadlessEngine.Response.ok(HELP);
            case "LIST" -> engine.list();
            case "READ" -> engine.read(arg);
            case "WRITE" -> engine.write(arg, body.text());
            case "PASTE" -> engine.paste(body.text());
            case "REPLY" -> engine.reply(arg);
            case "CANCEL" -> engine.cancel();
            default -> HeadlessEngine.Response.err("Unknown command '" + verb + "'. Send HELP.");
        };
    }

    private static Body readBody(BufferedReader in) throws IOException {
        StringBuilder sb = new StringBuilder();
        boolean tooLarge = false;
        String line;
        while ((line = in.readLine()) != null) {
            if (line.strip().equals(END)) {
                return new Body(tooLarge ? "" : sb.toString(), tooLarge);
            }
            if (!tooLarge) {
                sb.append(line).append('\n');
                if (sb.length() > MAX_BODY_CHARS) {
                    tooLarge = true;
                    sb.setLength(0);
                }
            }
        }
        return null;
    }

    private static void send(PrintStream out, HeadlessEngine.Response r) {
        out.print(r.status());
        out.print('\n');
        String text = r.text();
        if (text != null && !text.isEmpty()) {
            out.print(text);
            if (!text.endsWith("\n")) {
                out.print('\n');
            }
        }
        out.print(END);
        out.print('\n');
        out.flush();
    }

    private static void fail(String message) {
        System.err.println("CodeClip headless: " + message);
        System.exit(2);
    }
}