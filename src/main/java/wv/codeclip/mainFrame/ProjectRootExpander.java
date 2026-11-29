package wv.codeclip.mainFrame;

import wv.codeclip.io.ProjectSettings;
import wv.codeclip.ui.UserNotifier;

import javax.swing.JOptionPane;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * GUI-only helper: when files are added from a folder ABOVE the current project
 * directory, proposes expanding the directory to that folder and moving the
 * project's buildinfo.properties along. If the target already has a
 * buildinfo.properties, proposes deleting the current one and using the
 * existing one (its info is shown in the question).
 *
 * Deliberately not referenced by any headless class.
 */
public final class ProjectRootExpander {

    public static final String BUILD_INFO_FILE = "buildinfo.properties";

    public enum Choice { EXPAND, KEEP, CANCEL }

    /**
     * @param currentBuildInfo buildinfo.properties in the current root, or null if none
     * @param targetBuildInfo  buildinfo.properties in the suggested root, or null if none
     */
    public record Proposal(File currentRoot, File newRoot, File currentBuildInfo, File targetBuildInfo) {}

    private ProjectRootExpander() {}

    /**
     * Returns a proposal when the common parent folder of the added files is a strict
     * ancestor of the current root (and not a drive root); otherwise null.
     */
    public static Proposal propose(File currentRoot, List<File> dropped) {
        if (currentRoot == null || dropped == null || dropped.isEmpty()) {
            return null;
        }
        Path root = currentRoot.toPath().toAbsolutePath().normalize();
        Path common = null;
        for (File f : dropped) {
            if (f == null) {
                continue;
            }
            File dir = f.isDirectory() ? f : f.getParentFile();
            if (dir == null) {
                continue;
            }
            Path p = dir.toPath().toAbsolutePath().normalize();
            if (common == null) {
                common = p;
                continue;
            }
            while (common != null && !p.startsWith(common)) {
                common = common.getParent();
            }
            if (common == null) {
                return null;
            }
        }
        if (common == null || common.getParent() == null) {
            return null;
        }
        if (common.equals(root) || !root.startsWith(common)) {
            return null;
        }
        File newRoot = common.toFile();
        File cur = new File(currentRoot, BUILD_INFO_FILE);
        File target = new File(newRoot, BUILD_INFO_FILE);
        return new Proposal(currentRoot, newRoot, cur.isFile() ? cur : null, target.isFile() ? target : null);
    }

    public static Choice ask(Component parent, Proposal p) {
        StringBuilder sb = new StringBuilder();
        sb.append("The added files come from above the current project directory.\n\n");
        sb.append("Current directory:\n  ").append(p.currentRoot().getAbsolutePath()).append("\n\n");
        sb.append("Suggested directory:\n  ").append(p.newRoot().getAbsolutePath()).append("\n\n");

        boolean both = p.currentBuildInfo() != null && p.targetBuildInfo() != null;
        if (both) {
            sb.append("The suggested directory ALREADY has a buildinfo.properties:\n");
            appendInfo(sb, p.targetBuildInfo());
            sb.append("\nIf you expand, the CURRENT buildinfo.properties will be DELETED and the\n")
              .append("settings above will be used. The one that would be deleted:\n");
            appendInfo(sb, p.currentBuildInfo());
        } else if (p.currentBuildInfo() != null) {
            sb.append("The current buildinfo.properties will be MOVED to the suggested directory\n")
              .append("(name, checkpoint, protocol and backup settings are kept):\n");
            appendInfo(sb, p.currentBuildInfo());
        } else if (p.targetBuildInfo() != null) {
            sb.append("The suggested directory already has a buildinfo.properties; its settings will be used:\n");
            appendInfo(sb, p.targetBuildInfo());
        } else {
            sb.append("There is no buildinfo.properties in either directory.\n");
        }
        sb.append("\nExpand the project directory?");

        JTextArea area = new JTextArea(sb.toString());
        area.setEditable(false);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        area.setCaretPosition(0);
        JScrollPane scroll = new JScrollPane(area);
        int lines = sb.toString().split("\n", -1).length;
        scroll.setPreferredSize(new Dimension(640, Math.max(160, Math.min(420, 30 + lines * 17))));

        Object[] options = {"Expand Directory", "Keep Current Directory", "Cancel"};
        // When the question involves deleting a buildinfo.properties, default to the safe choice.
        Object initial = both ? options[1] : options[0];
        int idx = UserNotifier.showOptionDialog(parent, scroll, "Expand Project Directory",
                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, options, initial);
        if (idx == 0) {
            return Choice.EXPAND;
        }
        if (idx == 1) {
            return Choice.KEEP;
        }
        return Choice.CANCEL;
    }

    /**
     * Moves the current buildinfo.properties to the new root, or deletes it when the
     * new root already has one. Returns a log note, or null when nothing was done.
     */
    public static String migrateBuildInfo(Proposal p) throws IOException {
        File cur = p.currentBuildInfo();
        File target = p.targetBuildInfo();
        if (cur == null) {
            return null;
        }
        if (target != null) {
            Files.deleteIfExists(cur.toPath());
            return "deleted " + cur.getAbsolutePath() + " (using " + target.getAbsolutePath() + ")";
        }
        File dest = new File(p.newRoot(), BUILD_INFO_FILE);
        Files.move(cur.toPath(), dest.toPath());
        return "moved " + cur.getAbsolutePath() + " -> " + dest.getAbsolutePath();
    }

    private static void appendInfo(StringBuilder sb, File file) {
        ProjectSettings ps = new ProjectSettings(file.getParentFile(), null);
        sb.append("  Project name:      ").append(orNone(ps.loadProjectName())).append('\n');
        sb.append("  Checkpoint name:   ").append(orNone(ps.loadCheckpointName())).append('\n');
        sb.append("  Protocols folder:  ").append(orNone(ps.loadProtocolsDirectory())).append('\n');
        sb.append("  Backup folder:     ").append(orNone(ps.loadBackupDirectory())).append('\n');
        sb.append("  Permanent chkpt:   ").append(ps.loadPermanentCheckpointEnabled()).append('\n');
        sb.append("  Language:          ").append(orNone(ps.loadProjectMode())).append('\n');
        sb.append("  Build:             ").append(buildLine(file)).append('\n');
    }

    private static String orNone(String s) {
        return s == null || s.isBlank() ? "(not set)" : s;
    }

    private static String buildLine(File file) {
        String no = null;
        String ts = null;
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                int eq = line.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if (k.equals("BUILD_NO")) {
                    no = v;
                } else if (k.equals("LAST_UPDATED")) {
                    ts = v;
                }
            }
        } catch (IOException e) {
            // unreadable: shown as "(none)" below
        }
        if (no == null && ts == null) {
            return "(none)";
        }
        return "#" + (no != null ? no : "?") + " --- " + (ts != null ? ts : "?");
    }
}