package wv.codeclip.headless;

import wv.codeclip.commands.CommandArgs;
import wv.codeclip.model.PatchChange;
import wv.codeclip.model.PatchException;
import wv.codeclip.patch.PatchDuplicateDetector;
import wv.codeclip.patch.PatchParser;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import wv.codeclip.html.HtmlSmartPasteExtractor;
import wv.codeclip.html.HtmlStructuralPatcher;

/**
 * Headless command engine: LIST / READ / WRITE / PASTE / REPLY / CANCEL.
 * No Swing, no repository, no checkpoints, no settings. Everything is computed
 * in memory first (plan) and only written when no confirmation is outstanding.
 */
final class HeadlessEngine {

    record Response(String status, String text) {
        static Response ok(String text) {
            return new Response("OK", text);
        }

        static Response err(String text) {
            return new Response("ERR", text);
        }
    }

    private sealed interface Op permits PatchOp, FileOp {
    }

    private record PatchOp(int index, String text) implements Op {
    }

    private record FileOp(String path, String code) implements Op {
    }

    private static final class Pending {
        final List<Op> ops;
        final Map<String, Boolean> decisions = new HashMap<>();
        int id;
        String key;

        Pending(List<Op> ops) {
            this.ops = ops;
        }
    }

    private static final class Plan {
        final Map<String, String> contents = new LinkedHashMap<>();   // rel -> new text (LF)
        final Map<String, String> original = new HashMap<>();         // rel -> text on disk (LF)
        final Map<String, Boolean> crlf = new HashMap<>();
        final Set<String> created = new HashSet<>();
        final Map<String, String> kind = new HashMap<>();
        final List<String> errors = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        final List<String> okBlocks = new ArrayList<>();
    }

    private static final int MAX_FILES_PER_PASTE = 50;
    private static final int MAX_INDEX = 20_000;
    private static final int MAX_READ_FILES = 20;

    private final HeadlessPathGuard guard;
    private final PatchDuplicateDetector dup = new PatchDuplicateDetector();
    private Pending pending;
    private int nextId = 1;

    HeadlessEngine(HeadlessPathGuard guard) {
        this.guard = guard;
    }

    // ------------------------------------------------------------------
    // Commands
    // ------------------------------------------------------------------

    Response list() {
        Map<String, Long> index = scan();
        StringBuilder sb = new StringBuilder(index.size() + " file(s)\n");
        for (Map.Entry<String, Long> e : index.entrySet()) {
            sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        }
        return Response.ok(sb.toString());
    }

    Response read(String arg) {
        if (arg == null || arg.isBlank()) {
            return Response.err("Usage: READ path[, path2, ...]");
        }
        Map<String, Long> index = scan();
        StringBuilder sb = new StringBuilder();
        int ok = 0;
        int errors = 0;
        int count = 0;
        for (String raw : arg.split(",")) {
            String name = raw.strip();
            if (name.isEmpty()) {
                continue;
            }
            if (++count > MAX_READ_FILES) {
                sb.append("✗ too many files in one READ (max ").append(MAX_READ_FILES).append(")\n");
                errors++;
                break;
            }
            try {
                String rel = resolveExisting(name, index.keySet());
                String text = readDisk(rel).replace("\r\n", "\n");
                sb.append("==").append(rel).append("==\n").append(text);
                if (!text.endsWith("\n")) {
                    sb.append('\n');
                }
                ok++;
            } catch (HeadlessPathGuard.Denied d) {
                sb.append("✗ ").append(name).append(": ").append(d.getMessage()).append('\n');
                errors++;
            }
        }
        String status = errors == 0 ? "OK" : ok > 0 ? "PARTIAL" : "ERR";
        return new Response(status, sb.toString());
    }

    Response write(String pathArg, String body) {
        String note = discardPending();
        if (pathArg == null || pathArg.isBlank()) {
            return Response.err("Usage: WRITE path/file.ext  (then the body, then the end line)");
        }
        List<Op> ops = new ArrayList<>();
        ops.add(new FileOp(pathArg.strip(), body));
        return withNote(execute(new Pending(ops)), note);
    }

    Response paste(String body) {
        String note = discardPending();
        for (String c : new String[]{"Enable", "Copy", "Move", "Delete"}) {
            if (CommandArgs.hasCommand(body, c)) {
                return Response.err("@@" + c + " is not available in headless mode. "
                        + "Use LIST, READ, WRITE or PASTE. Nothing was applied.");
            }
        }
        List<HtmlSmartPasteExtractor.Entry> entries = new HtmlSmartPasteExtractor(body).extract();
        if (entries.isEmpty()) {
            return Response.err("No @@PATCH blocks or #@FileStart:/#@FileEnd blocks found.");
        }
        List<Op> ops = new ArrayList<>();
        int idx = 0;
        for (HtmlSmartPasteExtractor.Entry e : entries) {
            if (e instanceof HtmlSmartPasteExtractor.PatchEntry pe) {
                ops.add(new PatchOp(idx, pe.text()));
            } else if (e instanceof HtmlSmartPasteExtractor.FileEntry fe) {
                ops.add(new FileOp(fe.relativePath(), fe.code()));
            }
            idx++;
        }
        return withNote(execute(new Pending(ops)), note);
    }

    Response reply(String arg) {
        if (pending == null) {
            return Response.err("No confirmation is pending.");
        }
        String[] parts = arg == null ? new String[0] : arg.strip().split("\\s+");
        if (parts.length != 2) {
            return Response.err("Usage: REPLY <id> yes|no");
        }
        int id;
        try {
            id = Integer.parseInt(parts[0]);
        } catch (NumberFormatException e) {
            return Response.err("Usage: REPLY <id> yes|no");
        }
        if (id != pending.id) {
            return Response.err("The pending confirmation is #" + pending.id + ", not #" + id + ".");
        }
        Boolean d = parseYesNo(parts[1]);
        if (d == null) {
            return Response.err("Answer must be yes or no.");
        }
        Pending p = pending;
        p.decisions.put(p.key, d);
        pending = null;
        return execute(p);
    }

    Response cancel() {
        if (pending == null) {
            return Response.err("Nothing is pending.");
        }
        pending = null;
        return Response.ok("Pending paste discarded. Nothing was written.");
    }

    // ------------------------------------------------------------------
    // Execution: plan (no side effects) -> commit
    // ------------------------------------------------------------------

    private Response execute(Pending p) {
        Plan plan;
        try {
            plan = plan(p.ops, p.decisions);
        } catch (HeadlessFindReplace.NeedConfirmation nc) {
            p.id = nextId++;
            p.key = nc.key;
            pending = p;
            return new Response("CONFIRM " + p.id, nc.question
                    + "\n\nAnswer with:  REPLY " + p.id + " yes   or   REPLY " + p.id + " no"
                    + "\nCANCEL discards the whole paste. Nothing is written until every question is answered.");
        }
        pending = null;
        return commit(plan);
    }

    private Plan plan(List<Op> ops, Map<String, Boolean> decisions) {
        Plan plan = new Plan();
        Map<String, Long> index = scan();
        for (Op op : ops) {
            if (op instanceof PatchOp po) {
                planPatch(po, plan, index, decisions);
            } else if (op instanceof FileOp fo) {
                planFile(fo, plan, index);
            }
        }
        if (plan.contents.size() > MAX_FILES_PER_PASTE) {
            plan.errors.add("Too many files in one paste (max " + MAX_FILES_PER_PASTE + "). Nothing was written.");
            plan.contents.clear();
            plan.okBlocks.clear();
        }
        return plan;
    }

    private void planFile(FileOp fo, Plan plan, Map<String, Long> index) {
        try {
            String rel = resolveFileTarget(fo.path(), knownNames(index, plan));
            String code = fo.code() == null ? "" : fo.code();
            if (code.length() > HeadlessPathGuard.MAX_FILE_BYTES) {
                throw new HeadlessPathGuard.Denied("file is larger than 2 MB");
            }
            Path p = guard.resolve(rel);
            boolean onDisk = Files.exists(p, LinkOption.NOFOLLOW_LINKS);
            if (onDisk) {
                if (!plan.original.containsKey(rel)) {
                    loadForPlan(rel, plan);
                }
            } else if (!plan.contents.containsKey(rel)) {
                plan.created.add(rel);
            }
            plan.contents.put(rel, code.replace("\r\n", "\n"));
            plan.kind.put(rel, plan.created.contains(rel) ? "created" : "overwritten");
        } catch (HeadlessPathGuard.Denied d) {
            plan.errors.add(fo.path() + ": " + d.getMessage());
        }
    }

    private void planPatch(PatchOp po, Plan plan, Map<String, Long> index, Map<String, Boolean> decisions) {
        String text = po.text();
        String title = PatchParser.extractTitle(text);
        String label = title != null ? title : "patch #" + (po.index() + 1);

        if (dup.check(text) == PatchDuplicateDetector.Result.DUPLICATE) {
            String key = "dup#" + po.index();
            Boolean d = decisions.get(key);
            if (d == null) {
                throw new HeadlessFindReplace.NeedConfirmation(key,
                        "This patch looks identical to one applied recently: " + label
                        + "\nApply it again?");
            }
            if (!d) {
                plan.notes.add("skipped duplicate patch: " + label);
                return;
            }
        }

        List<PatchChange> changes;
        try {
            changes = new PatchParser().parse(text);
        } catch (IllegalArgumentException e) {
            String[] parts = PatchParser.splitRawBlock(e.getMessage());
            plan.errors.add("Patch format error in " + label + ": " + parts[0]);
            return;
        }
        if (changes.isEmpty()) {
            plan.errors.add(label + ": the patch contains no changes.");
            return;
        }

        Map<String, String> work = new LinkedHashMap<>();
        Set<String> failed = new LinkedHashSet<>();
        int blockErrors = 0;

        for (int ci = 0; ci < changes.size(); ci++) {
            PatchChange change = changes.get(ci);
            String requested = change.fileName();
            String rel;
            String code;
            try {
                rel = resolveExisting(requested, knownNames(index, plan));
                if (failed.contains(rel)) {
                    continue;
                }
                code = work.containsKey(rel) ? work.get(rel)
                        : plan.contents.containsKey(rel) ? plan.contents.get(rel)
                        : loadForPlan(rel, plan);
            } catch (HeadlessPathGuard.Denied d) {
                plan.errors.add(requested + ": " + d.getMessage());
                blockErrors++;
                continue;
            }
            try {
                work.put(rel, applyOne(rel, change, code, "fuzzy#" + po.index() + "#" + ci, decisions));
            } catch (PatchException e) {
                plan.errors.add(requested + ": " + e.getMessage());
                failed.add(rel);
                blockErrors++;
            }
        }

        for (Map.Entry<String, String> e : work.entrySet()) {
            if (failed.contains(e.getKey())) {
                continue;
            }
            plan.contents.put(e.getKey(), e.getValue());
            if (!plan.created.contains(e.getKey())) {
                plan.kind.put(e.getKey(), "patched");
            }
        }
        if (blockErrors == 0) {
            plan.okBlocks.add(text);
        }
    }

    private String applyOne(String rel, PatchChange change, String code, String key,
                            Map<String, Boolean> decisions) throws PatchException {
        String name = rel.substring(rel.lastIndexOf('/') + 1);
        return switch (change) {
            case PatchChange.FindReplace fr ->
                HeadlessFindReplace.apply(name, code, fr.find(), fr.replace(), key, decisions);
            case PatchChange.MethodReplace mr ->
                HtmlStructuralPatcher.applyMethodReplace(name, code, mr.methodName(), mr.replace());
            case PatchChange.InsertMethod im -> {
                if (im.afterMethod() != null) {
                    yield HtmlStructuralPatcher.applyInsertAfter(name, code, im.afterMethod(), im.code());
                }
                HtmlStructuralPatcher.ExistingMatch existing =
                        HtmlStructuralPatcher.findExistingForInsert(name, code, im.code());
                if (existing != null) {
                    if (existing.identicalToIncoming()) {
                        yield code;
                    }
                    throw new PatchException("@@INSERT_METHOD: '" + existing.name() + "' already exists in "
                            + name + " with different content. Use @@METHOD: " + existing.name()
                            + " / @@REPLACE: to overwrite it.", name);
                }
                yield HtmlStructuralPatcher.applyInsertDefault(name, code, im.code());
            }
        };
    }

    private Response commit(Plan plan) {
        List<String> lines = new ArrayList<>();
        List<String> errors = new ArrayList<>(plan.errors);
        int written = 0;

        for (Map.Entry<String, String> e : plan.contents.entrySet()) {
            String rel = e.getKey();
            String content = e.getValue();
            boolean isNew = plan.created.contains(rel);
            if (!isNew && content.equals(plan.original.get(rel))) {
                lines.add("  unchanged: " + rel);
                continue;
            }
            try {
                Path p = guard.resolve(rel);
                if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)
                        && !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    throw new HeadlessPathGuard.Denied("not a regular file");
                }
                Path parent = p.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                String out = plan.crlf.getOrDefault(rel, false) ? content.replace("\n", "\r\n") : content;
                Files.writeString(p, out, StandardCharsets.UTF_8);
                written++;
                lines.add("  " + plan.kind.getOrDefault(rel, "written") + ": " + rel);
            } catch (HeadlessPathGuard.Denied | IOException ex) {
                errors.add(rel + ": write failed — " + ex.getMessage());
            }
        }
        if (errors.size() == plan.errors.size()) {
            for (String t : plan.okBlocks) {
                dup.record(t);
            }
        }

        StringBuilder sb = new StringBuilder("changed " + written + " file(s)\n");
        for (String l : lines) {
            sb.append(l).append('\n');
        }
        for (String n : plan.notes) {
            sb.append("  note: ").append(n).append('\n');
        }
        if (!errors.isEmpty()) {
            sb.append("errors ").append(errors.size()).append(":\n");
            for (String err : errors) {
                sb.append("  ✗ ").append(err).append('\n');
            }
        }
        String status = errors.isEmpty() ? "OK" : written > 0 ? "PARTIAL" : "ERR";
        return new Response(status, sb.toString());
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private String discardPending() {
        if (pending != null) {
            pending = null;
            return "(note: a previous unanswered confirmation was discarded; nothing from it was written)";
        }
        return "";
    }

    private static Response withNote(Response r, String note) {
        if (note.isEmpty()) {
            return r;
        }
        return new Response(r.status(), note + "\n" + r.text());
    }

    private static Boolean parseYesNo(String s) {
        switch (s.toLowerCase(java.util.Locale.ROOT)) {
            case "yes", "y", "evet", "e", "accept" -> {
                return Boolean.TRUE;
            }
            case "no", "n", "hayir", "hayır", "h", "reject" -> {
                return Boolean.FALSE;
            }
            default -> {
                return null;
            }
        }
    }

    private static List<String> knownNames(Map<String, Long> index, Plan plan) {
        List<String> names = new ArrayList<>(index.keySet());
        for (String k : plan.contents.keySet()) {
            if (!names.contains(k)) {
                names.add(k);
            }
        }
        return names;
    }

    private static String lastSegment(String rel) {
        return rel.substring(rel.lastIndexOf('/') + 1);
    }

    /** Finds an existing project file by bare name or relative path. */
    private String resolveExisting(String name, Collection<String> names) throws HeadlessPathGuard.Denied {
        String norm = guard.normalize(name);
        String bare = lastSegment(norm);
        for (String rel : names) {
            if (rel.equalsIgnoreCase(norm)) {
                return rel;
            }
        }
        List<String> matches = new ArrayList<>();
        for (String rel : names) {
            if (!lastSegment(rel).equalsIgnoreCase(bare)) {
                continue;
            }
            if (!norm.contains("/") || rel.toLowerCase(java.util.Locale.ROOT)
                    .endsWith("/" + norm.toLowerCase(java.util.Locale.ROOT))) {
                matches.add(rel);
            }
        }
        if (matches.size() == 1) {
            return matches.get(0);
        }
        if (matches.isEmpty()) {
            throw new HeadlessPathGuard.Denied("file not found in the project: " + name
                    + " (use LIST to see the available files)");
        }
        throw new HeadlessPathGuard.Denied("ambiguous name '" + name + "' matches " + matches
                + " — use a longer relative path");
    }

    /** Target for a whole-file write: existing file if the name is known, otherwise a new path. */
    private String resolveFileTarget(String path, Collection<String> names) throws HeadlessPathGuard.Denied {
        String norm = guard.normalize(path);
        for (String rel : names) {
            if (rel.equalsIgnoreCase(norm)) {
                return rel;
            }
        }
        if (norm.contains("/")) {
            return norm;
        }
        List<String> matches = new ArrayList<>();
        for (String rel : names) {
            if (lastSegment(rel).equalsIgnoreCase(norm)) {
                matches.add(rel);
            }
        }
        if (matches.isEmpty()) {
            return norm;
        }
        if (matches.size() == 1) {
            return matches.get(0);
        }
        throw new HeadlessPathGuard.Denied("ambiguous name '" + path + "' matches " + matches
                + " — use a longer relative path");
    }

    private String loadForPlan(String rel, Plan plan) throws HeadlessPathGuard.Denied {
        String raw = readDisk(rel);
        boolean crlf = raw.contains("\r\n");
        String lf = crlf ? raw.replace("\r\n", "\n") : raw;
        plan.crlf.put(rel, crlf);
        plan.original.put(rel, lf);
        return lf;
    }

    private String readDisk(String rel) throws HeadlessPathGuard.Denied {
        Path p = guard.resolve(rel);
        try {
            BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!a.isRegularFile()) {
                throw new HeadlessPathGuard.Denied(rel + " is not a regular file");
            }
            if (a.size() > HeadlessPathGuard.MAX_FILE_BYTES) {
                throw new HeadlessPathGuard.Denied(rel + " is larger than 2 MB");
            }
            byte[] bytes = Files.readAllBytes(p);
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (NoSuchFileException e) {
            throw new HeadlessPathGuard.Denied("file not found: " + rel);
        } catch (CharacterCodingException e) {
            throw new HeadlessPathGuard.Denied(rel + " is not valid UTF-8 text");
        } catch (IOException e) {
            throw new HeadlessPathGuard.Denied("cannot read " + rel + ": " + e.getMessage());
        }
    }

    /** Visible project files (relative path with '/', size). Links, hidden, protocol and backup folders are skipped. */
    private Map<String, Long> scan() {
        Map<String, Long> out = new TreeMap<>(
                String.CASE_INSENSITIVE_ORDER.thenComparing(Comparator.naturalOrder()));
        Path root = guard.root();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root)) {
                        if (attrs.isSymbolicLink() || attrs.isOther()) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        Path name = dir.getFileName();
                        if (name != null && HeadlessPathGuard.isDeniedDirName(name.toString())) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile() || attrs.size() > HeadlessPathGuard.MAX_FILE_BYTES) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (out.size() >= MAX_INDEX) {
                        return FileVisitResult.TERMINATE;
                    }
                    String rel = root.relativize(file).toString().replace('\\', '/');
                    try {
                        guard.normalize(rel);
                        out.put(rel, attrs.size());
                    } catch (HeadlessPathGuard.Denied ignored) {
                        // not visible to headless
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // return what was collected
        }
        return out;
    }
}