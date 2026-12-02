package com.localtools.jmeter.importer;

import javax.swing.JMenu;
import javax.swing.JMenuItem;
import javax.swing.MenuElement;

import org.apache.jmeter.gui.action.ActionRouter;
import org.apache.jmeter.gui.plugin.MenuCreator;

/** Adds "Import Postman Collection" and "Import HAR" under the JMeter Tools menu. */
public class ImportMenuCreator implements MenuCreator {

    @Override
    public JMenuItem[] getMenuItemsAtLocation(MENU_LOCATION location) {
        if (location != MENU_LOCATION.TOOLS) {
            return new JMenuItem[0];
        }
        JMenuItem postman = new JMenuItem("Import Postman Collection (JSON)");
        postman.setActionCommand(ImportCommand.IMPORT_POSTMAN);
        postman.addActionListener(ActionRouter.getInstance());

        JMenuItem har = new JMenuItem("Import HAR file");
        har.setActionCommand(ImportCommand.IMPORT_HAR);
        har.addActionListener(ActionRouter.getInstance());

        return new JMenuItem[] {postman, har};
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
