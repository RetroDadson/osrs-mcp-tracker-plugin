package dev.osrsmcp;

import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.PluginPanel;

import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;

/**
 * Side panel with the "Sync now" button and when the plugin last synced / will next sync. Reads
 * {@link SyncController#status()} on the EDT: on a 1-second timer (so the "x min ago" text stays
 * current) and whenever the controller reports a change.
 */
public class OsrsMcpPanel extends PluginPanel {
    private static final long MINUTE_MS = 60_000;

    private final transient SyncController syncController;
    private final JLabel lastSyncedLabel = new JLabel();
    private final JLabel nextSyncLabel = new JLabel();
    private final JLabel statusLabel = new JLabel();
    private final JButton syncNowButton = new JButton("Sync now");
    private final Timer refreshTimer;

    OsrsMcpPanel(SyncController syncController, Runnable onSyncNow) {
        this.syncController = syncController;

        setLayout(new BorderLayout());
        setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JPanel content = new JPanel();
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.setBackground(ColorScheme.DARK_GRAY_COLOR);

        JLabel title = new JLabel("OSRS MCP Tracker");
        title.setFont(FontManager.getRunescapeBoldFont());
        content.add(leftAligned(title));
        content.add(Box.createRigidArea(new Dimension(0, 8)));

        JLabel explainer = new JLabel("<html>Your data syncs hourly while you're logged in, plus on login, on logout, "
                + "when your Slayer task changes, when you level up and when you complete a quest or diary task. "
                + "Press <b>Sync now</b> when you want it fresher.</html>");
        explainer.setFont(FontManager.getRunescapeSmallFont());
        content.add(leftAligned(explainer));
        content.add(Box.createRigidArea(new Dimension(0, 10)));

        content.add(leftAligned(lastSyncedLabel));
        content.add(leftAligned(nextSyncLabel));
        content.add(leftAligned(statusLabel));
        content.add(Box.createRigidArea(new Dimension(0, 10)));

        syncNowButton.setFocusPainted(false);
        syncNowButton.addActionListener(e -> {
            syncNowButton.setEnabled(false);
            onSyncNow.run();
        });
        content.add(leftAligned(syncNowButton));

        add(content, BorderLayout.NORTH);

        refreshTimer = new Timer(1000, e -> refresh());
        syncController.setListener(() -> SwingUtilities.invokeLater(this::refresh));
        refresh();
        refreshTimer.start();
    }

    void shutDown() {
        refreshTimer.stop();
        syncController.setListener(null);
    }

    private void refresh() {
        SyncController.Status status = syncController.status();

        lastSyncedLabel.setText("Last synced: " + (status.lastSuccessAt < 0 ? "not yet" : ago(status.now - status.lastSuccessAt)));
        nextSyncLabel.setText("Next sync: " + nextSyncText(status));
        statusLabel.setText(statusText(status));
        syncNowButton.setEnabled(status.canSyncNow());
    }

    static String nextSyncText(SyncController.Status status) {
        if (!status.loggedIn) return "when you log in";
        long untilMs = status.nextDueAt - status.now;
        if (untilMs < MINUTE_MS) return "in under a minute";
        long minutes = (untilMs + MINUTE_MS - 1) / MINUTE_MS;
        return "in ~" + minutes + " min";
    }

    static String statusText(SyncController.Status status) {
        if (status.inFlight) return "Syncing...";
        if (!status.loggedIn) return "Log in to sync";
        if (status.lastResult == null) return " ";
        switch (status.lastResult.getStatus()) {
            case SUCCESS:
                return "Synced OK";
            case NO_TOKEN:
                return "<html>Add your token in the plugin settings</html>";
            case NOT_VERIFIED:
                return "<html>Couldn't verify your token for this character - check it on the website</html>";
            case RATE_LIMITED:
                return "Server busy - try again in a moment";
            case FAILED:
            default:
                return "<html>Sync failed - it will retry in a few minutes</html>";
        }
    }

    static String ago(long elapsedMs) {
        if (elapsedMs < MINUTE_MS) return "just now";
        long minutes = elapsedMs / MINUTE_MS;
        if (minutes < 60) return minutes + " min ago";
        long hours = minutes / 60;
        return hours + (hours == 1 ? " hour ago" : " hours ago");
    }

    private static Component leftAligned(javax.swing.JComponent component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        return component;
    }
}
