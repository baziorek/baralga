package org.remast.baralga.gui;

import java.awt.AWTException;
import java.awt.Image;
import java.awt.SystemTray;
import java.awt.event.ActionListener;

import javax.swing.AbstractAction;
import javax.swing.ImageIcon;
import javax.swing.JFrame;
import javax.swing.JPopupMenu;
import javax.swing.JSeparator;
import javax.swing.SwingUtilities;

import org.jdesktop.swinghelper.tray.JXTrayIcon;
import org.remast.baralga.FormatUtils;
import org.remast.baralga.gui.actions.ChangeProjectAction;
import org.remast.baralga.gui.actions.ExitAction;
import org.remast.baralga.gui.actions.StartAction;
import org.remast.baralga.gui.actions.StopAction;
import org.remast.baralga.gui.events.BaralgaEvent;
import org.remast.baralga.gui.model.PresentationModel;
import org.remast.baralga.model.Project;
import org.remast.util.TextResourceBundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.eventbus.Subscribe;

/**
 * Tray icon for quick start, stop and switching of project activities.
 * @author remast
 */
public class TrayIcon {

    /** The bundle for internationalized texts. */
    private static final TextResourceBundle textBundle = TextResourceBundle.getBundle(TrayIcon.class);

    /** The logger. */
    private static final Logger log = LoggerFactory.getLogger(TrayIcon.class);

    /** The standard icon image. */
    private static final Image NORMAL_ICON = new ImageIcon(BaralgaMain.class.getResource("/icons/baralga_logo_32.png")).getImage();

    /** The icon image when an activity is running. */
    private static final Image ACTIVE_ICON = new ImageIcon(BaralgaMain.class.getResource("/icons/baralga_logo_red_32.png")).getImage();

    /**
     * Whether the dorkbox SystemTray implementation is used. On Linux (e.g.
     * KDE Plasma on Wayland) the AWT system tray icon is displayed but mouse
     * events are never delivered to the application, so a native
     * StatusNotifierItem based tray is required instead.
     */
    private static final boolean USE_DORKBOX_TRAY = isLinux();

    private static boolean isLinux() {
        final String osName = System.getProperty("os.name", "").toLowerCase();
        return osName.contains("linux") || osName.contains("nux");
    }

    /** The model. */
    private final PresentationModel model;

    /** The main frame used to restore the window from the tray. */
    private final MainFrame mainFrame;

    /** The tray icon. */
    private JXTrayIcon trayIcon;

    /** The dorkbox system tray used on Linux. */
    private dorkbox.systemTray.SystemTray dorkboxTray;

    /** The menu of the tray icon. */
    private JPopupMenu menu = new JPopupMenu();

    public TrayIcon(final PresentationModel model, final MainFrame mainFrame) {
        this.model = model;
        this.mainFrame = mainFrame;
        this.model.getEventBus().register(this);

        buildMenu();

        if (USE_DORKBOX_TRAY) {
            initDorkboxTray();
        }

        trayIcon = new JXTrayIcon(NORMAL_ICON); //$NON-NLS-1$
        trayIcon.setToolTip(textBundle.textFor("Global.Title"));
        trayIcon.setJPopupMenu(menu);
        trayIcon.setImageAutoSize(true);

        trayIcon.addActionListener(event -> {
            // Show main frame if it is not already shown
            showMainFrame();
        });

        if (model.isActive()) {
            trayIcon.setImage(ACTIVE_ICON);
            trayIcon.setToolTip(textBundle.textFor("Global.Title") + " - " + model.getSelectedProject() + textBundle.textFor("MainFrame.9") + FormatUtils.formatTime(model.getStart()));
        }

    }

    /**
     * Shows (or restores) the main frame.
     */
    private void showMainFrame() {
        if (!mainFrame.isVisible()) {
            mainFrame.setVisible(true);
        }

        mainFrame.setState(JFrame.NORMAL);
        mainFrame.requestFocus();
    }

    /**
     * Initializes the dorkbox system tray used on Linux.
     */
    private void initDorkboxTray() {
        dorkboxTray = dorkbox.systemTray.SystemTray.get(BaralgaMain.class.getName());
        if (dorkboxTray == null) {
            log.warn("Dorkbox system tray is not supported on this platform, falling back to AWT tray icon.");
            return;
        }

        dorkboxTray.setImage(model.isActive() ? ACTIVE_ICON : NORMAL_ICON);
        dorkboxTray.setTooltip(textBundle.textFor("Global.Title"));
        buildDorkboxMenu();
    }

    /**
     * Wraps an {@link ActionListener} so that it is executed on the EDT. The
     * dorkbox system tray invokes menu callbacks on its own dispatch thread.
     */
    private static ActionListener onEdt(final ActionListener listener) {
        return event -> SwingUtilities.invokeLater(() -> listener.actionPerformed(event));
    }

    /**
     * Builds the context menu of the dorkbox system tray.
     */
    private void buildDorkboxMenu() {
        if (dorkboxTray == null) {
            return;
        }

        final dorkbox.systemTray.Menu dorkboxMenu = dorkboxTray.getMenu();

        // Remove all existing entries (the menu itself stays attached to the tray icon).
        for (dorkbox.systemTray.Entry entry : dorkboxMenu.getEntries()) {
            dorkboxMenu.remove(entry);
        }

        // Entry to restore the main window (replaces the single click action
        // of the AWT tray icon which is not available for native trays).
        dorkboxMenu.add(new dorkbox.systemTray.MenuItem(
                textBundle.textFor("TrayIcon.ShowWindow"), //$NON-NLS-1$
                onEdt(event -> showMainFrame())));
        dorkboxMenu.add(new dorkbox.systemTray.Separator());

        final ExitAction exitAction = new ExitAction(null, model);
        dorkboxMenu.add(new dorkbox.systemTray.MenuItem(
                String.valueOf(exitAction.getValue(AbstractAction.NAME)),
                onEdt(exitAction)));

        dorkboxMenu.add(new dorkbox.systemTray.Separator());

        for (Project project : model.getProjectList()) {
            final ChangeProjectAction changeAction = new ChangeProjectAction(model, project);
            dorkboxMenu.add(new dorkbox.systemTray.MenuItem(
                    String.valueOf(changeAction.getValue(AbstractAction.NAME)),
                    onEdt(changeAction)));
        }

        dorkboxMenu.add(new dorkbox.systemTray.Separator());

        if (model.isActive()) {
            final StopAction stopAction = new StopAction(model);
            dorkboxMenu.add(new dorkbox.systemTray.MenuItem(
                    String.valueOf(stopAction.getValue(AbstractAction.NAME)),
                    onEdt(stopAction)));
        } else {
            final StartAction startAction = new StartAction(null, model);
            dorkboxMenu.add(new dorkbox.systemTray.MenuItem(
                    String.valueOf(startAction.getValue(AbstractAction.NAME)),
                    onEdt(startAction)));
        }
    }

    /**
     * Build the context menu of the tray icon.
     */
    private void buildMenu() {
        menu.removeAll();
        final ExitAction exitAction = new ExitAction(null, model);
        exitAction.putValue(AbstractAction.SMALL_ICON, null);
        menu.add(exitAction);

        // Add separator
        menu.add(new JSeparator());

        for (Project project : model.getProjectList()) {
        	final ChangeProjectAction changeAction = new ChangeProjectAction(model, project);
            menu.add(changeAction);
        }

        // Add separator
        menu.add(new JSeparator());

        if (model.isActive()) {
        	final StopAction stopAction = new StopAction(model);
        	stopAction.putValue(AbstractAction.SMALL_ICON, null);
            menu.add(stopAction);
        } else {
        	final StartAction startAction = new StartAction(null, model);
        	startAction.putValue(AbstractAction.SMALL_ICON, null);
            menu.add(startAction);
        }
    }

    /**
     * Show the tray icon.
     */
    public void show() {
    	if (USE_DORKBOX_TRAY && dorkboxTray != null) {
    		dorkboxTray.setEnabled(true);
    		return;
    	}
    	if (SystemTray.isSupported()) {
    		SystemTray tray = SystemTray.getSystemTray(); 
    		try {
    			tray.add(trayIcon);
    		} catch (AWTException e) {
    			log.error(e.getLocalizedMessage(), e);
    		}
    	}
    }

    /**
     * Hide the tray icon.
     */
    public void hide() {
    	if (USE_DORKBOX_TRAY && dorkboxTray != null) {
    		dorkboxTray.setEnabled(false);
    		return;
    	}
    	if (SystemTray.isSupported()) {
    		SystemTray.getSystemTray().remove(trayIcon);        
    	}
    }

    @Subscribe 
    public void update(final Object eventObject) {
        if (eventObject instanceof BaralgaEvent) {
            BaralgaEvent event = (BaralgaEvent) eventObject;

            switch (event.getType()) {

                case BaralgaEvent.PROJECT_ACTIVITY_STARTED:
                    this.updateStart();
                    break;

                case BaralgaEvent.PROJECT_ACTIVITY_STOPPED:
                    this.updateStop();
                    break;

                case BaralgaEvent.PROJECT_CHANGED:
                    this.buildMenu();
                    this.buildDorkboxMenu();

                    if (model.isActive()) {
                        this.updateToolTip();
                    }
                    
                    break;

                case BaralgaEvent.PROJECT_ADDED:
                    this.buildMenu();
                    this.buildDorkboxMenu();
                    break;

                case BaralgaEvent.PROJECT_REMOVED:
                    this.buildMenu();
                    this.buildDorkboxMenu();
                    break;
                    
                case BaralgaEvent.START_CHANGED:
                    this.updateToolTip();
                    break;
                    
            }
        }
    }

    /**
     * Executed on events that change the title.
     */    
    private void updateToolTip() {
        final String toolTip;
        if (model.isActive()) {
            toolTip = textBundle.textFor("Global.Title") + " - " + model.getSelectedProject() + textBundle.textFor("MainFrame.9") + FormatUtils.formatTime(model.getStart());
        } else {
            toolTip = textBundle.textFor("Global.Title") + " - " + textBundle.textFor("MainFrame.12") + FormatUtils.formatTime(model.getStop());
        }

        trayIcon.setToolTip(toolTip);
        if (dorkboxTray != null) {
            dorkboxTray.setTooltip(toolTip);
        }
    }

    /**
     * Executed on start event.
     */    
    private void updateStop() {
        this.trayIcon.setImage(NORMAL_ICON);
        if (dorkboxTray != null) {
            dorkboxTray.setImage(NORMAL_ICON);
            buildDorkboxMenu();
        }
        updateToolTip();
        this.buildMenu();
    }

    /**
     * Executed on start event.
     */    
    private void updateStart() {
        this.trayIcon.setImage(ACTIVE_ICON);
        if (dorkboxTray != null) {
            dorkboxTray.setImage(ACTIVE_ICON);
            buildDorkboxMenu();
        }
        updateToolTip();
        this.buildMenu();
    }

}
