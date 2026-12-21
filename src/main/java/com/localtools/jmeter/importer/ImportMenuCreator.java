package com.localtools.jmeter.importer;

import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.MenuElement;

import org.apache.jmeter.gui.action.ActionRouter;
import org.apache.jmeter.gui.plugin.MenuCreator;

/** Adds the import entries under the JMeter Tools menu. */
public class ImportMenuCreator implements MenuCreator {

    @Override
    public JMenuItem[] getMenuItemsAtLocation(MENU_LOCATION location) {
        if (location != MENU_LOCATION.TOOLS) {
            return new JMenuItem[0];
        }
        return new JMenuItem[] {
            item("Import Script / Collection (HAR, Postman, OpenAPI, k6, Locust, Gatling, LoadRunner, NeoLoad)...", ImportCommand.IMPORT_ANY)
        };
    }

    private static JMenuItem item(String text, String command) {
        JMenuItem i = new JMenuItem(text);
        i.setActionCommand(command);
        i.addActionListener(ActionRouter.getInstance());
        return i;
    }

    @Override
    public JMenu[] getTopLevelMenus() {
        return new JMenu[0];
    }

    @Override
    public boolean localeChanged(MenuElement menu) {
        return false;
    }

    @Override
    public void localeChanged() {
        // English only
    }
}
