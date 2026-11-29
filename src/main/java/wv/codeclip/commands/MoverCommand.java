package wv.codeclip.commands;

import wv.codeclip.model.ClassRepository;
import wv.codeclip.patch.PatchUndoManager;
import wv.codeclip.ui.UserNotifier;

import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.KeyboardFocusManager;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Handles "@@Move" (mode-agnostic, works for any loaded file). Accepted forms:
 *
 *   @@Move OldName.java -> new/relative/path.java
 *   @@Move OldName.java -> some/folder/            (folder keeps the file name)
 *   @@Move A.java, B.java -> some/folder/          (several files, one folder)
 *   several @@Move lines, or one @@Move followed by one "a -> b" per line
 *
 * All moves of one message are planned first, shown to the user in ONE
 * confirmation dialog, and only then written to disk. The whole batch is one
 * undo entry. Never routed through Smart Paste and not available in headless
 * mode (HeadlessEngine rejects it).
 *
 * Relative destinations resolve against the directory root (HtmlDirectory /
 * GenericDirectory / ...); when none is given they resolve against the source
 * file's own parent directory.
 */
public class MoverCommand {

    private final ClassRepository repo;
    private final Runnable refreshCallback;
    private final Consumer<String> statusLogger;
    private final BiConsumer<String, String> addPanelCallback;
    private final Consumer<String> removePanelCallback;
    private final PatchUndoManager undoManager;
    private Component parentComponent;

    private record MovePlan(String oldPath, File oldFile, File newFile, String code) {}

    public MoverCommand(ClassRepository repo, Runnable refreshCallback,
            Consumer<String> statusLogger, BiConsumer<String, String> addPanelCallback,
            Consumer<String> removePanelCallback, PatchUndoManager undoManager) {
        this.repo = repo;
        this.refreshCallback = refreshCallback;
        this.statusLogger = statusLogger;
        this.addPanelCallback = addPanelCallback;
        this.removePanelCallback = removePanelCallback;
        this.undoManager = undoManager;
    }

    /** Optional owner for the confirmation dialog (falls back to the active window). */
    public void setParentComponent(Component parentComponent) {
        this.parentComponent = parentComponent;
    }

    /**
     * @param text        command text containing one or more @@Move instructions
     * @param projectRoot root directory to resolve relative destination paths
     *                    against; may be null (falls back to the source file's
     *                    own parent directory)
     * @return true when at least one file was moved
     */
    public boolean handle(String text, File projectRoot) {
        List<CommandArgs.MoveSpec> specs = CommandArgs.parseMoves(text);
        if (specs.isEmpty()) {
            log("@@Move ERROR: expected format \"@@Move OldName -> new/path\"");
            return false;
        }

        List<MovePlan> plans = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        Set<String> plannedSources = new HashSet<>();
        Set<String> plannedTargets = new HashSet<>();

        for (CommandArgs.MoveSpec spec : specs) {
            List<String> sources = splitSources(spec.source());
            boolean many = sources.size() > 1;
            for (String src : sources) {
                planOne(src, spec.destination(), many, projectRoot,
                        plans, problems, plannedSources, plannedTargets);
            }
        }

        for (String p : problems) {
            log("@@Move ERROR: " + p);
        }
        if (plans.isEmpty()) {
            return false;
        }

        if (!confirm(plans, problems, projectRoot)) {
            log("@@Move cancelled: nothing was moved");
            return false;
        }
        return execute(plans, projectRoot);
    }

    // ------------------------------------------------------------------
    // Planning
    // ------------------------------------------------------------------

    private static List<String> splitSources(String s) {
        List<String> out = new ArrayList<>();
        for (String part : s.split("[,;]")) {
            String t = part.strip();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        if (out.isEmpty()) {
            out.add(s.strip());
        }
        return out;
    }

    private void planOne(String src, String dest, boolean forceDir, File projectRoot,
            List<MovePlan> plans, List<String> problems,
            Set<String> plannedSources, Set<String> plannedTargets) {

        List<Map.Entry<String, File>> matches = CommandArgs.resolve(repo, src);
        if (matches.isEmpty()) {
            problems.add("\"" + src + "\" not found in loaded classes");
            return;
        }
        if (matches.size() > 1) {
            StringBuilder sb = new StringBuilder("\"" + src + "\" is ambiguous, it matches:");
            for (Map.Entry<String, File> e : matches) {
                sb.append("\n      ").append(e.getKey());
            }
            sb.append("\n    (use a longer relative path)");
            problems.add(sb.toString());
            return;
        }

        String oldPath = matches.get(0).getKey();
        File oldFile = matches.get(0).getValue();
        if (!plannedSources.add(oldPath)) {
            return; // the same file was listed twice
        }

        File base = baseFor(oldFile, projectRoot);
        File newFile = resolveDestination(base, oldFile, dest, forceDir);
        if (newFile == null) {
            problems.add("invalid destination \"" + dest + "\" for " + oldFile.getName());
            return;
        }

        String oldNorm = oldFile.toPath().toAbsolutePath().normalize().toString();
        String newNorm = newFile.getPath();
        if (oldNorm.equals(newNorm)) {
            problems.add(oldFile.getName() + " is already at that location");
            return;
        }
        if (oldNorm.equalsIgnoreCase(newNorm) && newFile.exists()) {
            problems.add(oldFile.getName() + ": only the letter case differs; case-only renames are not supported");
            return;
        }
        if (newFile.exists()) {
            problems.add("destination already exists: " + newNorm);
            return;
        }
        if (repo.getClassCodeMap().containsKey(newNorm)) {
            problems.add("destination is already loaded: " + newNorm);
            return;
        }
        if (!plannedTargets.add(newNorm.toLowerCase())) {
            problems.add("two files would be moved to the same destination: " + newNorm);
            return;
        }

        String code = repo.getClassCodeMap().get(oldPath);
        plans.add(new MovePlan(oldPath, oldFile, newFile, code != null ? code : ""));
    }

    private static File baseFor(File oldFile, File projectRoot) {
        return projectRoot != null ? projectRoot : oldFile.getParentFile();
    }

    /**
     * Resolves the destination. It is treated as a folder when it ends with '/',
     * is "." or empty, is an existing directory, or has no extension while the
     * source has one. A folder keeps the source file name.
     */
    private static File resolveDestination(File base, File oldFile, String dest, boolean forceDir) {
        try {
            String d = dest.strip().replace('\\', '/');
            boolean explicitDir = d.endsWith("/");
            while (d.startsWith("./")) {
                d = d.substring(2);
            }
            boolean absolute = d.matches("^[A-Za-z]:/.*");
            if (!absolute) {
                while (d.startsWith("/")) {
                    d = d.substring(1);
                }
            }
            boolean here = d.isEmpty() || d.equals(".");
            File candidate = here ? base : (absolute ? new File(d) : new File(base, d));

            boolean isDir = forceDir || explicitDir || here || candidate.isDirectory();
            if (!isDir && !candidate.isFile()) {
                String last = d.substring(d.lastIndexOf('/') + 1);
                boolean noExt = last.equals("..") || last.lastIndexOf('.') <= 0;
                if (noExt && oldFile.getName().lastIndexOf('.') > 0) {
                    isDir = true;
                }
            }
            File target = isDir ? new File(candidate, oldFile.getName()) : candidate;
            return target.toPath().toAbsolutePath().normalize().toFile();
        } catch (RuntimeException e) {
            return null; // illegal path characters etc.
        }
    }

    // ------------------------------------------------------------------
    // Confirmation
    // ------------------------------------------------------------------

    private boolean confirm(List<MovePlan> plans, List<String> problems, File projectRoot) {
        StringBuilder sb = new StringBuilder();
        for (MovePlan p : plans) {
            File base = baseFor(p.oldFile(), projectRoot);
            sb.append(display(p.oldFile(), base)).append("\n    -> ")
              .append(display(p.newFile(), base)).append("\n");
        }
        if (!problems.isEmpty()) {
            sb.append("\nSkipped (cannot be moved):\n");
            for (String p : problems) {
                sb.append("  - ").append(p).append("\n");
            }
        }

        JTextArea area = new JTextArea(sb.toString());
        area.setEditable(false);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        area.setCaretPosition(0);
        JScrollPane scroll = new JScrollPane(area);
        int lines = sb.toString().split("\n", -1).length;
        scroll.setPreferredSize(new Dimension(580, Math.max(90, Math.min(360, 28 + lines * 17))));

        JPanel panel = new JPanel(new BorderLayout(0, 8));
        panel.add(new JLabel("<html>Move " + plans.size() + " file(s) on disk?<br>"
                + "Each file is written to its new location and removed from the old one. "
                + "Undo reverts the whole move.</html>"), BorderLayout.NORTH);
        panel.add(scroll, BorderLayout.CENTER);

        Component parent = parentComponent != null
                ? parentComponent
                : KeyboardFocusManager.getCurrentKeyboardFocusManager().getActiveWindow();
        int answer = UserNotifier.showConfirmDialog(parent, panel, "Confirm Move",
                JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE);
        return answer == JOptionPane.YES_OPTION;
    }

    private static String display(File f, File base) {
        if (base != null) {
            try {
                Path b = base.toPath().toAbsolutePath().normalize();
                Path p = f.toPath().toAbsolutePath().normalize();
                if (p.startsWith(b) && !p.equals(b)) {
                    return b.relativize(p).toString().replace('\\', '/');
                }
            } catch (RuntimeException ignored) {
                // fall through to the absolute path
            }
        }
        return f.getAbsolutePath();
    }

    // ------------------------------------------------------------------
    // Execution
    // ------------------------------------------------------------------

    private boolean execute(List<MovePlan> plans, File projectRoot) {
        List<MovePlan> done = new ArrayList<>();
        for (MovePlan p : plans) {
            try {
                File parentDir = p.newFile().getParentFile();
                if (parentDir != null && !parentDir.exists() && !parentDir.mkdirs()) {
                    log("@@Move ERROR: failed to create directory " + parentDir.getAbsolutePath());
                    continue;
                }
                Files.writeString(p.newFile().toPath(), p.code());
                try {
                    Files.deleteIfExists(p.oldFile().toPath());
                } catch (IOException e) {
                    Files.deleteIfExists(p.newFile().toPath()); // don't leave a duplicate behind
                    throw e;
                }
                done.add(p);
            } catch (IOException e) {
                log("@@Move ERROR: " + p.oldFile().getName() + ": " + e.getMessage());
            }
        }
        if (done.isEmpty()) {
            return false;
        }

        // One undo entry for the whole batch: old paths get their content back,
        // new paths are deleted.
        Map<String, String> snapshot = new LinkedHashMap<>();
        for (MovePlan p : done) {
            snapshot.put(p.oldPath(), p.code());
            snapshot.put(p.newFile().getAbsolutePath(), null);
        }
        MovePlan first = done.get(0);
        String title = done.size() == 1
                ? "Move: " + first.oldFile().getName() + " -> "
                        + display(first.newFile(), baseFor(first.oldFile(), projectRoot))
                : "Move: " + done.size() + " files (" + first.oldFile().getName() + ", ...)";
        undoManager.pushUndo(snapshot, title);

        for (MovePlan p : done) {
            String newPath = p.newFile().getAbsolutePath();
            boolean disabled = repo.getDisabledClasses().remove(p.oldPath());
            repo.getClassCodeMap().remove(p.oldPath());
            repo.getClassFileMap().remove(p.oldPath());
            repo.getCheckpointCodeMap().remove(p.oldPath());

            repo.getClassCodeMap().put(newPath, p.code());
            repo.getClassFileMap().put(newPath, p.newFile());
            repo.setCheckpoint(newPath, p.code());
            if (disabled) {
                repo.getDisabledClasses().add(newPath);
            }

            if (removePanelCallback != null) removePanelCallback.accept(p.oldPath());
            if (addPanelCallback != null) addPanelCallback.accept(newPath, p.newFile().getName());

            log("@@Move: " + p.oldFile().getName() + " -> "
                    + display(p.newFile(), baseFor(p.oldFile(), projectRoot)));
        }
        refreshCallback.run();
        if (done.size() > 1) {
            log("@@Move: " + done.size() + " file(s) moved");
        }
        return true;
    }

    private void log(String line) {
        if (statusLogger != null) {
            statusLogger.accept(line);
        }
    }
}