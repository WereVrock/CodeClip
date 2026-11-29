package wv.codeclip.headless;

import wv.codeclip.AppMode;
import wv.codeclip.io.ClipboardService;
import wv.codeclip.modecontext.ModeContext;

import javax.swing.*;
import java.awt.*;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.function.Consumer;
import wv.codeclip.html.HtmlDirectory;

/**
 * System > Headless Access…  Starts/stops the loopback server for THIS CodeClip
 * instance and shows the connection info to paste into the AI host app.
 * Closing the dialog does not stop the server; closing CodeClip does.
 */
public final class HeadlessAccessDialog {

    private static final String OFF_TEXT = """
            Headless Access is OFF.

            1. Set a checkpoint (System > Checkpoint).
            2. Tick the checkbox above and press Start.
            3. Copy the connection info and paste it into your AI app.

            Works in HTML mode only (for now). The folder the AI can reach is the
            HTML Directory shown above. Nothing is executed, only files are read
            and written inside that folder.
            """;

    private static HeadlessServer server;
    private static JDialog dialog;

    private HeadlessAccessDialog() {
    }

    public static void show(JFrame parent, Consumer<String> log, Runnable onChanged) {
        if (dialog != null && dialog.isDisplayable()) {
            dialog.setVisible(true);
            dialog.toFront();
            return;
        }
        JDialog dlg = new JDialog(parent, "Headless Access", false);
        dlg.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        dialog = dlg;

        JLabel status = new JLabel();
        status.setFont(status.getFont().deriveFont(Font.BOLD));
        JTextField rootField = new JTextField();
        rootField.setEditable(false);
        JCheckBox cp = new JCheckBox("I set a checkpoint. Headless writes can only be recovered from it (Undo does not cover them).");
        JButton toggle = new JButton();
        JTextArea info = new JTextArea(20, 78);
        info.setEditable(false);
        info.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JButton copy = new JButton("Copy Connection Info");
        JButton copyFull = new JButton("Copy Info + Patch Format");
        JButton close = new JButton("Close");

        Runnable refresh = () -> {
            boolean on = server != null;
            File dir = HtmlDirectory.isSet() ? HtmlDirectory.get() : null;
            status.setText(on ? "ON: listening on " + server.baseUrl() + " (this computer only)" : "OFF");
            rootField.setText(on ? server.root().toString()
                    : dir != null ? dir.getAbsolutePath() : "(HTML directory not set)");
            toggle.setText(on ? "Stop Headless Access" : "Start Headless Access");
            cp.setEnabled(!on);
            copy.setEnabled(on);
            copyFull.setEnabled(on);
            info.setText(on ? server.connectionInfo() : OFF_TEXT);
            info.setCaretPosition(0);
        };

        toggle.addActionListener(e -> {
            if (server != null) {
                server.stop();
                server = null;
                log.accept("Headless access stopped.");
                refresh.run();
                return;
            }
            if (!ModeContext.isHtmlMode()) {
                JOptionPane.showMessageDialog(dlg,
                        "Headless currently works in HTML mode only (current mode: "
                                + ModeContext.getMode() + ").",
                        "Headless Access", JOptionPane.WARNING_MESSAGE);
                return;
            }
            File dir = HtmlDirectory.isSet() ? HtmlDirectory.get() : null;
            if (dir == null) {
                JOptionPane.showMessageDialog(dlg,
                        "No HTML project directory is set.\nLoad your project first (or File > HTML Directory…).",
                        "Headless Access", JOptionPane.WARNING_MESSAGE);
                return;
            }
            if (!cp.isSelected()) {
                JOptionPane.showMessageDialog(dlg,
                        "Set a checkpoint first (System > Checkpoint), then tick the checkbox.",
                        "Headless Access", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            try {
                Path root = HeadlessServer.validateRoot(dir);
                server = HeadlessServer.start(root,
                        line -> SwingUtilities.invokeLater(() -> log.accept(line)),
                        () -> SwingUtilities.invokeLater(onChanged));
                log.accept("Headless access started: " + server.baseUrl() + " root=" + root);
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(dlg, ex.getMessage(),
                        "Headless Access", JOptionPane.ERROR_MESSAGE);
            }
            refresh.run();
        });

        copy.addActionListener(e -> {
            if (server != null) {
                new ClipboardService().write(server.connectionInfo());
            }
        });
        copyFull.addActionListener(e -> {
            if (server != null) {
                new ClipboardService().write(server.connectionInfo()
                        + "\n----- Patch format (HTML mode) -----\n"
                        + "(Ignore any mention of @@Enable/@@Copy/@@Move/@@Delete below: they are not available "
                        + "over headless. Use /list and /read instead.)\n\n"
                        + AppMode.HTML.getInstructions());
            }
        });
        close.addActionListener(e -> dlg.dispose());

        JPanel top = new JPanel(new GridLayout(0, 1, 0, 4));
        top.add(status);
        JPanel rootRow = new JPanel(new BorderLayout(6, 0));
        rootRow.add(new JLabel("Project root:"), BorderLayout.WEST);
        rootRow.add(rootField, BorderLayout.CENTER);
        top.add(rootRow);
        top.add(cp);
        JPanel toggleRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        toggleRow.add(toggle);
        top.add(toggleRow);

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        buttons.add(copy);
        buttons.add(copyFull);
        buttons.add(close);

        dlg.getRootPane().setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));
        dlg.setLayout(new BorderLayout(8, 8));
        dlg.add(top, BorderLayout.NORTH);
        dlg.add(new JScrollPane(info), BorderLayout.CENTER);
        dlg.add(buttons, BorderLayout.SOUTH);

        refresh.run();
        dlg.pack();
        dlg.setLocationRelativeTo(parent);
        dlg.setVisible(true);
    }
}