package com.localtools.jmeter.importer;

import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GraphicsEnvironment;
import java.awt.GridLayout;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.AbstractTableModel;

import org.apache.jmeter.gui.GuiPackage;
import org.apache.jmeter.gui.action.Load;
import org.apache.jmeter.save.SaveService;
import org.apache.jorphan.collections.HashTree;

/**
 * The single import dialog: pick files, preview/select requests, tune options, generate the JMX.
 * The file type filter restricts what can be added, and the Options tab only shows the options that
 * make sense for the file types that are actually loaded.
 */
public final class ImportDialog extends JFrame {

    private static final long serialVersionUID = 1L;
    private static File lastDir;
    private static ImportDialog current;

    private final transient ActionEvent event;
    private final JComboBox<Importer.Type> typeBox = new JComboBox<>(Importer.Type.values());
    private final DefaultListModel<File> fileModel = new DefaultListModel<>();
    private final JList<File> fileList = new JList<>(fileModel);
    private final JButton removeButton = new JButton("Remove selected");
    private final JButton clearButton = new JButton("Clear all");
    private final JButton selectAllButton = new JButton("Select all");
    private final JButton selectNoneButton = new JButton("Select none");
    private final JButton copyReportButton = new JButton("Copy report");
    private final JButton saveReportButton = new JButton("Save report");
    private final JButton importButton = new JButton("Import");
    private final JTextField envField = new JTextField();
    private final JPanel envRow = new JPanel(new BorderLayout(6, 0));
    /** Parsed models of the files in {@link #fileModel}, kept per file so one file can be removed alone. */
    private final transient Map<File, ImportModel> loaded = new LinkedHashMap<>();
    private final transient List<ImportModel.Node> rows = new ArrayList<>();
    private final JPanel hostPanel = new JPanel();
    private final JLabel status = new JLabel(" ");
    private boolean adjusting;

    // ---- options (all created once, shown or hidden by file type) ----
    private final JSpinner threads = new JSpinner(new SpinnerNumberModel(1, 1, 100000, 1));
    private final JSpinner rampUp = new JSpinner(new SpinnerNumberModel(1, 0, 100000, 1));
    private final JSpinner loops = new JSpinner(new SpinnerNumberModel(1, -1, 1000000, 1));
    private final JTextField baseUrl = new JTextField();

    private final JCheckBox cookies = new JCheckBox("Add HTTP Cookie Manager");
    private final JCheckBox defaults = new JCheckBox("Add HTTP Request Defaults (first host)");
    private final JCheckBox assertions = new JCheckBox(
            "Add Response Code assertions (HAR / Postman / OpenAPI / k6 / Locust / Gatling)");
    private final JCheckBox hostVar = new JCheckBox("Use ${host} variables instead of hard-coded host names");

    private final JCheckBox timers = new JCheckBox("Add recorded waiting time as Constant Timers");
    private final JCheckBox skipStatic = new JCheckBox("Skip static files (images, css, js, fonts)");
    private final JCheckBox pages = new JCheckBox("Group pages into Transaction Controllers", true);

    private final JCheckBox scripts = new JCheckBox(
            "Include Postman scripts as JSR223 (Groovy) Pre / Post Processors", true);
    private final JCheckBox scriptsPre = new JCheckBox("Pre-request scripts -> JSR223 PreProcessor", true);
    private final JCheckBox scriptsTest = new JCheckBox("Test scripts -> JSR223 PostProcessor", true);

    private final JCheckBox graphql = new JCheckBox("Use the GraphQL HTTP Request sampler for GraphQL requests", true);
    private final JCheckBox csv = new JCheckBox("Keep variables in a CSV Data Set Config instead of User Defined Variables");

    private final JRadioButton replace = new JRadioButton("Replace current plan", true);
    private final JRadioButton merge = new JRadioButton("Merge into current plan");
    private final JRadioButton saveOnly = new JRadioButton("Save .jmx only");

    private final JPanel optionsBody = new JPanel();
    private final Set<JCheckBox> visible = new HashSet<>();

    /** A group of options that only applies to some file types (empty set = always shown). */
    private static final class Group {
        final EnumSet<Importer.Type> types;
        final List<JCheckBox> boxes;

        Group(EnumSet<Importer.Type> types, JCheckBox... boxes) {
            this.types = types;
            this.boxes = Arrays.asList(boxes);
        }

        String title() {
            if (types.isEmpty()) {
                return "General";
            }
            StringBuilder sb = new StringBuilder();
            for (Importer.Type t : types) {
                sb.append(sb.length() == 0 ? "" : " / ").append(t.shortName());
            }
            return sb.append(" options").toString();
        }
    }

    private final List<Group> groups = new ArrayList<>();

    private final AbstractTableModel tableModel = new AbstractTableModel() {
        private static final long serialVersionUID = 1L;
        private final String[] cols = {"Import", "Method", "Type", "Name", "URL", "Warnings"};

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return cols.length;
        }

        @Override
        public String getColumnName(int c) {
            return cols[c];
        }

        @Override
        public Class<?> getColumnClass(int c) {
            return c == 0 ? Boolean.class : String.class;
        }

        @Override
        public boolean isCellEditable(int r, int c) {
            return c == 0;
        }

        @Override
        public Object getValueAt(int r, int c) {
            ImportModel.Node n = rows.get(r);
            switch (c) {
                case 0: return n.selected;
                case 1: return n.req.method;
                case 2: return n.req.graphql ? "GraphQL" : "HTTP";
                case 3: return n.name;
                case 4: return n.req.url;
                default: return n.req.warnings.isEmpty() ? "" : "\u26A0 " + n.req.warnings.size();
            }
        }

        @Override
        public void setValueAt(Object v, int r, int c) {
            if (c == 0) {
                rows.get(r).selected = (Boolean) v;
            }
        }
    };

    private ImportDialog(Component owner, Importer.Type preset, ActionEvent event) {
        super("Import Script into JMeter");
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setResizable(true);
        if (owner instanceof java.awt.Frame && !((java.awt.Frame) owner).getIconImages().isEmpty()) {
            setIconImages(((java.awt.Frame) owner).getIconImages());
        }
        addWindowListener(new java.awt.event.WindowAdapter() {
            @Override
            public void windowClosed(java.awt.event.WindowEvent e) {
                if (current == ImportDialog.this) {
                    current = null;
                }
            }
        });
        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke("ESCAPE"), "closeImportWindow");
        getRootPane().getActionMap().put("closeImportWindow", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(ActionEvent e) {
                dispose();
            }
        });
        this.event = event;
        typeBox.setSelectedItem(preset);
        typeBox.addActionListener(e -> {
            if (!adjusting) {
                reloadAll();
            }
        });

        groups.add(new Group(EnumSet.noneOf(Importer.Type.class), cookies, defaults, assertions, hostVar));
        groups.add(new Group(EnumSet.of(Importer.Type.HAR, Importer.Type.K6, Importer.Type.LOCUST, Importer.Type.GATLING,
                Importer.Type.LOADRUNNER, Importer.Type.NEOLOAD), timers, skipStatic, pages));
        groups.add(new Group(EnumSet.of(Importer.Type.POSTMAN), scripts, scriptsPre, scriptsTest));
        groups.add(new Group(EnumSet.of(Importer.Type.HAR, Importer.Type.POSTMAN, Importer.Type.K6, Importer.Type.LOCUST,
                Importer.Type.GATLING, Importer.Type.LOADRUNNER, Importer.Type.NEOLOAD), graphql));
        groups.add(new Group(EnumSet.of(Importer.Type.POSTMAN, Importer.Type.OPENAPI, Importer.Type.K6, Importer.Type.LOCUST,
                Importer.Type.LOADRUNNER, Importer.Type.NEOLOAD), csv));
        scripts.addActionListener(e -> syncScriptBoxes());
        syncScriptBoxes();

        optionsBody.setLayout(new BoxLayout(optionsBody, BoxLayout.Y_AXIS));
        optionsBody.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Source & preview", sourcePanel());
        tabs.addTab("Options", new JScrollPane(optionsBody));
        tabs.addTab("Conversion report", reportPanel());
        tableModel.addTableModelListener(e -> refreshReport());
        getContentPane().add(tabs, BorderLayout.CENTER);
        getContentPane().add(buttons(), BorderLayout.SOUTH);
        refreshViews();
        syncFileButtons();
        fitToScreen();
    }

    /** Sizes and centers the window within the usable desktop bounds (never hides buttons behind the taskbar). */
    private void fitToScreen() {
        Rectangle bounds = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        setMaximizedBounds(bounds);
        int w = Math.min(980, Math.max(640, bounds.width - 40));
        int h = Math.min(700, Math.max(460, bounds.height - 40));
        setMinimumSize(new Dimension(Math.min(640, bounds.width), Math.min(460, bounds.height)));
        setSize(w, h);
        setLocation(bounds.x + (bounds.width - w) / 2, bounds.y + (bounds.height - h) / 2);
    }

    public static void open(Component owner, Importer.Type preset, ActionEvent e) {
        if (current != null && current.isDisplayable()) {
            if ((current.getExtendedState() & JFrame.ICONIFIED) != 0) {
                current.setExtendedState(JFrame.NORMAL);
            }
            current.setVisible(true);
            current.toFront();
            current.requestFocus();
            return;
        }
        current = new ImportDialog(owner, preset, e);
        current.setVisible(true);
        current.toFront();
        current.requestFocus();
    }

    // ---------- conversion report ----------

    private final javax.swing.JTextArea reportArea = new javax.swing.JTextArea();
    private final JLabel reportSummary = new JLabel(" ");
    private final JCheckBox saveReportWithPlan = new JCheckBox("Also save the report next to the .jmx file (<name>_report.txt)");

    private JPanel reportPanel() {
        reportArea.setEditable(false);
        reportArea.setFont(new java.awt.Font(java.awt.Font.MONOSPACED, java.awt.Font.PLAIN, 12));
        JPanel p = new JPanel(new BorderLayout(6, 6));
        p.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        JPanel top = new JPanel(new BorderLayout());
        top.add(reportSummary, BorderLayout.CENTER);
        JPanel btns = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        copyReportButton.addActionListener(e -> {
            java.awt.datatransfer.StringSelection sel = new java.awt.datatransfer.StringSelection(reportArea.getText());
            java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(sel, null);
            reportSummary.setText(currentReport().oneLine() + "  (copied to clipboard)");
        });
        saveReportButton.addActionListener(e -> saveReportAs());
        btns.add(copyReportButton);
        btns.add(saveReportButton);
        top.add(btns, BorderLayout.EAST);
        p.add(top, BorderLayout.NORTH);
        p.add(new JScrollPane(reportArea), BorderLayout.CENTER);
        p.add(saveReportWithPlan, BorderLayout.SOUTH);
        return p;
    }

    private ConversionReport currentReport() {
        List<ImportModel> models = new ArrayList<>();
        for (int i = 0; i < fileModel.size(); i++) {
            models.add(loaded.get(fileModel.get(i)));
        }
        return ConversionReport.build(models);
    }

    private void refreshReport() {
        if (fileModel.isEmpty()) {
            reportSummary.setText("Add files on the Source & preview tab to see the conversion report.");
            reportArea.setText("");
            return;
        }
        ConversionReport r = currentReport();
        reportSummary.setText(r.oneLine());
        reportArea.setText(r.toText());
        reportArea.setCaretPosition(0);
    }

    private void saveReportAs() {
        if (fileModel.isEmpty()) {
            return;
        }
        File first = fileModel.get(0);
        String base = first.getName().replaceFirst("\\.[^.]+$", "");
        JFileChooser fc = new JFileChooser(first.getParentFile());
        fc.setSelectedFile(new File(first.getParentFile(), base + "_report.txt"));
        if (fc.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            try {
                writeReport(fc.getSelectedFile());
            } catch (IOException ex) {
                JOptionPane.showMessageDialog(this, "Could not save the report: " + ex.getMessage(), "Report", JOptionPane.ERROR_MESSAGE);
            }
        }
    }

    private void writeReport(File f) throws IOException {
        java.nio.file.Files.write(f.toPath(), currentReport().toText().getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    // ---------- UI ----------

    private JPanel sourcePanel() {
        JPanel top = new JPanel(new BorderLayout(6, 6));
        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT));
        row1.add(new JLabel("File type:"));
        row1.add(typeBox);
        JButton add = new JButton("Add file(s)");
        add.addActionListener(e -> chooseFiles());
        removeButton.addActionListener(e -> removeSelected());
        clearButton.addActionListener(e -> {
            fileModel.clear();
            loaded.clear();
            refreshViews();
        });
        row1.add(add);
        row1.add(removeButton);
        row1.add(clearButton);

        fileList.setVisibleRowCount(4);
        fileList.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        fileList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                syncFileButtons();
            }
        });
        fileList.setCellRenderer(new DefaultListCellRenderer() {
            private static final long serialVersionUID = 1L;

            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                    boolean sel, boolean focus) {
                File f = (File) value;
                ImportModel m = loaded.get(f);
                String kind = m == null ? "?" : m.type.shortName();
                return super.getListCellRendererComponent(list,
                        f.getName() + "   [" + kind + "]   " + f.getParent(), index, sel, focus);
            }
        });
        fileList.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke("DELETE"), "removeFiles");
        fileList.getActionMap().put("removeFiles", new AbstractAction() {
            private static final long serialVersionUID = 1L;

            @Override
            public void actionPerformed(ActionEvent e) {
                removeSelected();
            }
        });

        envRow.add(new JLabel("Postman environment (optional):"), BorderLayout.WEST);
        envRow.add(envField, BorderLayout.CENTER);
        JButton envBrowse = new JButton("Browse");
        envBrowse.addActionListener(e -> {
            JFileChooser fc = newChooser();
            fc.setFileFilter(new FileNameExtensionFilter("Postman environment (*.json)", "json"));
            if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                lastDir = fc.getCurrentDirectory();
                envField.setText(fc.getSelectedFile().getAbsolutePath());
                reloadAll();
            }
        });
        envRow.add(envBrowse, BorderLayout.EAST);

        JPanel north = new JPanel(new BorderLayout(4, 4));
        north.add(row1, BorderLayout.NORTH);
        north.add(new JScrollPane(fileList), BorderLayout.CENTER);
        north.add(envRow, BorderLayout.SOUTH);
        top.add(north, BorderLayout.NORTH);

        JTable table = new JTable(tableModel) {
            private static final long serialVersionUID = 1L;

            @Override
            public String getToolTipText(java.awt.event.MouseEvent e) {
                int row = rowAtPoint(e.getPoint());
                if (row < 0 || row >= rows.size()) {
                    return null;
                }
                Req r = rows.get(row).req;
                StringBuilder sb = new StringBuilder("<html><b>").append(esc(r.method)).append(' ').append(esc(r.url)).append("</b>");
                if (r.body != null && !r.body.isEmpty()) {
                    sb.append("<br>Body: ").append(esc(r.body.length() > 300 ? r.body.substring(0, 300) + "..." : r.body));
                }
                for (String w : r.warnings) {
                    sb.append("<br>\u26A0 ").append(esc(w));
                }
                return sb.append("</html>").toString();
            }
        };
        table.setAutoResizeMode(JTable.AUTO_RESIZE_SUBSEQUENT_COLUMNS);
        table.getColumnModel().getColumn(0).setPreferredWidth(55);
        table.getColumnModel().getColumn(0).setMaxWidth(65);
        table.getColumnModel().getColumn(1).setPreferredWidth(70);
        table.getColumnModel().getColumn(1).setMaxWidth(85);
        table.getColumnModel().getColumn(2).setPreferredWidth(70);
        table.getColumnModel().getColumn(2).setMaxWidth(85);
        table.getColumnModel().getColumn(3).setPreferredWidth(210);
        table.getColumnModel().getColumn(4).setPreferredWidth(300);
        table.getColumnModel().getColumn(5).setPreferredWidth(75);
        table.getColumnModel().getColumn(5).setMaxWidth(90);

        hostPanel.setLayout(new BoxLayout(hostPanel, BoxLayout.Y_AXIS));
        JPanel hostWrap = new JPanel(new BorderLayout());
        hostWrap.setBorder(BorderFactory.createTitledBorder("Hosts (untick to exclude)"));
        hostWrap.setPreferredSize(new Dimension(210, 0));
        hostWrap.setMinimumSize(new Dimension(150, 0));
        hostWrap.add(new JScrollPane(hostPanel), BorderLayout.CENTER);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, new JScrollPane(table), hostWrap);
        split.setResizeWeight(0.78);
        top.add(split, BorderLayout.CENTER);

        JPanel south = new JPanel(new FlowLayout(FlowLayout.LEFT));
        selectAllButton.addActionListener(e -> setAll(true));
        selectNoneButton.addActionListener(e -> setAll(false));
        south.add(selectAllButton);
        south.add(selectNoneButton);
        south.add(status);
        top.add(south, BorderLayout.SOUTH);
        top.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        return top;
    }

    private JPanel buttons() {
        ButtonGroup g = new ButtonGroup();
        g.add(replace);
        g.add(merge);
        g.add(saveOnly);
        JPanel modes = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        modes.add(replace);
        modes.add(merge);
        modes.add(saveOnly);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 4));
        importButton.addActionListener(e -> doImport());
        JButton cancel = new JButton("Cancel");
        cancel.addActionListener(e -> dispose());
        actions.add(importButton);
        actions.add(cancel);
        getRootPane().setDefaultButton(importButton);
        JPanel p = new JPanel(new BorderLayout(8, 0));
        p.setBorder(BorderFactory.createEmptyBorder(2, 6, 4, 6));
        p.add(modes, BorderLayout.CENTER);
        p.add(actions, BorderLayout.EAST);
        return p;
    }

    private void syncFileButtons() {
        boolean hasFiles = !fileModel.isEmpty();
        boolean hasRows = !rows.isEmpty();
        removeButton.setEnabled(hasFiles && !fileList.isSelectionEmpty());
        clearButton.setEnabled(hasFiles);
        selectAllButton.setEnabled(hasRows);
        selectNoneButton.setEnabled(hasRows);
        copyReportButton.setEnabled(hasFiles);
        saveReportButton.setEnabled(hasFiles);
        saveReportWithPlan.setEnabled(hasFiles);
        importButton.setEnabled(hasRows);
    }

    private void syncScriptBoxes() {
        scriptsPre.setEnabled(scripts.isSelected());
        scriptsTest.setEnabled(scripts.isSelected());
    }

    // ---------- file handling ----------

    private Importer.Type selectedType() {
        return (Importer.Type) typeBox.getSelectedItem();
    }

    private JFileChooser newChooser() {
        JFileChooser fc = new JFileChooser(lastDir);
        fc.setAcceptAllFileFilterUsed(false);
        return fc;
    }

    /** The chooser only lists files that fit the chosen File type. */
    private FileNameExtensionFilter filterFor(Importer.Type t) {
        switch (t) {
            case HAR:
                return new FileNameExtensionFilter("HAR files (*.har, *.json, *.zip)", "har", "json", "zip");
            case POSTMAN:
                return new FileNameExtensionFilter("Postman collections (*.json, *.zip)", "json", "zip");
            case OPENAPI:
                return new FileNameExtensionFilter("Swagger / OpenAPI (*.json, *.yaml, *.yml, *.zip)", "json", "yaml", "yml", "zip");
            case K6:
                return new FileNameExtensionFilter("k6 scripts (*.js, *.mjs, *.ts, *.zip)", "js", "mjs", "ts", "zip");
            case LOCUST:
                return new FileNameExtensionFilter("Locust files (*.py, *.zip)", "py", "zip");
            case GATLING:
                return new FileNameExtensionFilter("Gatling simulations (*.java, *.scala, *.kt, *.kts, *.zip)",
                        "java", "scala", "kt", "kts", "zip");
            case LOADRUNNER:
                return new FileNameExtensionFilter("LoadRunner scripts (*.c, *.usr, *.zip)", "c", "usr", "zip");
            case NEOLOAD:
                return new FileNameExtensionFilter("NeoLoad projects (*.nlp, *.xml, *.json, *.yaml, *.yml, *.zip)",
                        "nlp", "xml", "json", "yaml", "yml", "zip");
            default:
                return new FileNameExtensionFilter("All supported (HAR, Postman, OpenAPI, scripts, projects, *.zip)",
                        "har", "json", "yaml", "yml", "js", "mjs", "ts", "py", "java", "scala", "kt", "kts", "c", "usr", "nlp", "xml", "zip");
        }
    }

    private void chooseFiles() {
        JFileChooser fc = newChooser();
        fc.setMultiSelectionEnabled(true);
        fc.setFileFilter(filterFor(selectedType()));
        if (fc.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) {
            return;
        }
        lastDir = fc.getCurrentDirectory();
        List<String> problems = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try {
            for (File f : fc.getSelectedFiles()) {
                if (fileModel.contains(f)) {
                    problems.add(f.getName() + ": already in the list (use Remove selected to delete it).");
                    continue;
                }
                try {
                    ImportModel m = Importer.load(f, selectedType(), currentEnv());
                    loaded.put(f, m);
                    fileModel.addElement(f);
                    addNotes(notes, f, m);
                } catch (Exception ex) {
                    problems.add(f.getName() + ": " + ex.getMessage());
                }
            }
        } finally {
            setCursor(Cursor.getDefaultCursor());
        }
        refreshViews();
        report("Some files were not added", problems);
        showNotes(notes);
    }

    private static void addNotes(List<String> notes, File f, ImportModel m) {
        int withWarnings = m.requestsWithWarnings();
        if (m.warnings.isEmpty() && withWarnings == 0) {
            return;
        }
        notes.add(f.getName() + " (" + m.type.shortName() + "): " + m.requests().size() + " request(s) found, "
                + withWarnings + " with warnings.");
        for (String w : m.warnings) {
            notes.add("   - " + w);
        }
        if (withWarnings > 0) {
            notes.add("   - Point at a request in the table to read its warnings.");
        }
    }

    private void showNotes(List<String> notes) {
        if (notes.isEmpty()) {
            return;
        }
        List<String> shown = notes.size() > 40 ? new ArrayList<>(notes.subList(0, 40)) : notes;
        if (shown != notes) {
            shown.add("... and " + (notes.size() - 40) + " more line(s).");
        }
        javax.swing.JTextArea area = new javax.swing.JTextArea(String.join("\n", shown), Math.min(16, shown.size() + 1), 80);
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        JOptionPane.showMessageDialog(this, new JScrollPane(area), "Import notes (nothing was dropped silently)",
                JOptionPane.INFORMATION_MESSAGE);
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private void removeSelected() {
        List<File> sel = fileList.getSelectedValuesList();
        if (sel.isEmpty()) {
            return;
        }
        for (File f : sel) {
            fileModel.removeElement(f);
            loaded.remove(f);
        }
        refreshViews();
    }

    /** Re-reads every file (File type or environment changed). Files that no longer fit are removed. */
    private void reloadAll() {
        List<File> files = new ArrayList<>();
        for (int i = 0; i < fileModel.size(); i++) {
            files.add(fileModel.get(i));
        }
        fileModel.clear();
        loaded.clear();
        List<String> problems = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        setCursor(Cursor.getPredefinedCursor(Cursor.WAIT_CURSOR));
        try {
            for (File f : files) {
                try {
                    ImportModel m = Importer.load(f, selectedType(), currentEnv());
                    loaded.put(f, m);
                    fileModel.addElement(f);
                    addNotes(notes, f, m);
                } catch (Exception ex) {
                    problems.add(f.getName() + " removed: " + ex.getMessage());
                }
            }
        } finally {
            setCursor(Cursor.getDefaultCursor());
        }
        refreshViews();
        report("Some files do not fit the selected File type", problems);
        showNotes(notes);
    }

    private File currentEnv() {
        String t = envField.getText().trim();
        return t.isEmpty() ? null : new File(t);
    }

    private void report(String title, List<String> problems) {
        if (!problems.isEmpty()) {
            JOptionPane.showMessageDialog(this, String.join("\n", problems), title, JOptionPane.WARNING_MESSAGE);
        }
    }

    // ---------- views ----------

    /** The file types that decide which options are shown. */
    private Set<Importer.Type> activeTypes() {
        Set<Importer.Type> t = EnumSet.noneOf(Importer.Type.class);
        for (ImportModel m : loaded.values()) {
            t.addAll(m.types());
        }
        if (t.isEmpty() && selectedType() != Importer.Type.AUTO) {
            t.add(selectedType());
        }
        return t;
    }

    private void refreshViews() {
        rows.clear();
        Set<String> hosts = new LinkedHashSet<>();
        for (int i = 0; i < fileModel.size(); i++) {
            ImportModel m = loaded.get(fileModel.get(i));
            if (m != null) {
                rows.addAll(m.requests());
                hosts.addAll(m.hosts());
            }
        }
        hostPanel.removeAll();
        for (String h : hosts) {
            boolean any = false;
            for (ImportModel.Node n : rows) {
                if (n.req.host().equals(h) && n.selected) {
                    any = true;
                }
            }
            JCheckBox cb = new JCheckBox(h, any);
            cb.addActionListener(e -> {
                for (ImportModel.Node n : rows) {
                    if (n.req.host().equals(h)) {
                        n.selected = cb.isSelected();
                    }
                }
                tableModel.fireTableDataChanged();
            });
            hostPanel.add(cb);
        }
        hostPanel.revalidate();
        hostPanel.repaint();
        tableModel.fireTableDataChanged();
        fileList.repaint();
        refreshReport();
        syncFileButtons();

        Set<Importer.Type> active = activeTypes();
        envRow.setVisible(active.contains(Importer.Type.POSTMAN)
                || (active.isEmpty() && selectedType() == Importer.Type.AUTO));
        int warned = 0;
        for (ImportModel.Node n : rows) {
            if (!n.req.warnings.isEmpty()) {
                warned++;
            }
        }
        status.setText(fileModel.isEmpty()
                ? "No files loaded."
                : fileModel.size() + " file(s), " + rows.size() + " requests, " + hosts.size() + " host(s) found"
                        + (warned > 0 ? ", " + warned + " with warnings" : ""));
        refreshOptions(active);
    }

    private void refreshOptions(Set<Importer.Type> active) {
        visible.clear();
        optionsBody.removeAll();

        JLabel info = new JLabel(active.isEmpty()
                ? "Add files on the Source & preview tab to see the options for their type (HAR, Postman, OpenAPI, k6, Locust, Gatling, LoadRunner, NeoLoad)."
                : "Showing options for: " + describe(active));
        info.setAlignmentX(Component.LEFT_ALIGNMENT);
        optionsBody.add(info);
        optionsBody.add(Box.createVerticalStrut(8));

        JPanel tg = new JPanel(new GridLayout(0, 2, 6, 6));
        tg.setBorder(BorderFactory.createTitledBorder("Thread Group"));
        tg.add(new JLabel("Threads (users)"));
        tg.add(threads);
        tg.add(new JLabel("Ramp-up (seconds)"));
        tg.add(rampUp);
        tg.add(new JLabel("Loop count (-1 = forever)"));
        tg.add(loops);
        tg.setAlignmentX(Component.LEFT_ALIGNMENT);
        optionsBody.add(tg);
        optionsBody.add(Box.createVerticalStrut(8));

        JPanel base = new JPanel(new BorderLayout(6, 0));
        base.setBorder(BorderFactory.createTitledBorder(
                "Base URL override (optional), e.g. https://test.example.com:8443/api"));
        base.add(baseUrl, BorderLayout.CENTER);
        base.setAlignmentX(Component.LEFT_ALIGNMENT);
        optionsBody.add(base);
        optionsBody.add(Box.createVerticalStrut(8));

        for (Group g : groups) {
            boolean show = g.types.isEmpty();
            for (Importer.Type t : g.types) {
                if (active.contains(t)) {
                    show = true;
                }
            }
            if (!show) {
                continue;
            }
            JPanel p = new JPanel(new GridLayout(0, 1));
            p.setBorder(BorderFactory.createTitledBorder(g.title()));
            for (JCheckBox b : g.boxes) {
                JPanel line = new JPanel(new FlowLayout(FlowLayout.LEFT, b == scriptsPre || b == scriptsTest ? 28 : 0, 0));
                line.add(b);
                p.add(line);
                visible.add(b);
            }
            if (g.boxes.contains(scripts)) {
                JLabel n = new JLabel("<html><i>Common pm.* calls are translated to Groovy; the original code stays as a "
                        + "comment in each script. Unsupported calls are logged when the test runs.</i></html>");
                p.add(n);
            }
            p.setAlignmentX(Component.LEFT_ALIGNMENT);
            optionsBody.add(p);
            optionsBody.add(Box.createVerticalStrut(8));
        }
        optionsBody.add(Box.createVerticalGlue());
        optionsBody.revalidate();
        optionsBody.repaint();
    }

    private static String describe(Set<Importer.Type> active) {
        List<String> names = new ArrayList<>();
        for (Importer.Type t : active) {
            names.add(t.shortName());
        }
        return String.join(" + ", names);
    }

    private void setAll(boolean v) {
        for (ImportModel.Node n : rows) {
            n.selected = v;
        }
        for (Component c : hostPanel.getComponents()) {
            if (c instanceof JCheckBox) {
                ((JCheckBox) c).setSelected(v);
            }
        }
        tableModel.fireTableDataChanged();
    }

    // ---------- import ----------

    /** An option counts only when its checkbox is currently shown. */
    private boolean on(JCheckBox b) {
        return visible.contains(b) && b.isSelected();
    }

    private ImportOptions options() {
        ImportOptions o = new ImportOptions();
        o.threads = (Integer) threads.getValue();
        o.rampUp = (Integer) rampUp.getValue();
        o.loops = (Integer) loops.getValue();
        o.baseUrl = baseUrl.getText();
        o.addTimers = on(timers);
        o.addCookieManager = on(cookies);
        o.addHttpDefaults = on(defaults);
        o.addAssertions = on(assertions);
        o.skipStatic = on(skipStatic);
        o.groupByPage = !visible.contains(pages) || pages.isSelected();
        o.hostVariable = on(hostVar);
        o.csvVariables = on(csv);
        o.scripts = on(scripts);
        o.scriptsPre = scriptsPre.isSelected();
        o.scriptsTest = scriptsTest.isSelected();
        o.graphqlSampler = on(graphql);
        return o;
    }

    private void doImport() {
        if (fileModel.isEmpty()) {
            JOptionPane.showMessageDialog(this, "Add at least one file first.", "Nothing to import",
                    JOptionPane.WARNING_MESSAGE);
            return;
        }
        List<ImportModel> models = new ArrayList<>();
        for (int i = 0; i < fileModel.size(); i++) {
            models.add(loaded.get(fileModel.get(i)));
        }
        File first = fileModel.get(0);
        String base = first.getName().replaceFirst("\\.[^.]+$", "");
        File out = new File(first.getParentFile(), base + ".jmx");
        File csvFile = new File(first.getParentFile(), base + "_variables.csv");
        if (out.exists() && JOptionPane.showConfirmDialog(this, out.getName() + " already exists. Overwrite?",
                "Overwrite?", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
            return;
        }
        try {
            HashTree tree = PlanWriter.write(models, options(), csvFile);
            try (OutputStream os = new FileOutputStream(out)) {
                SaveService.saveTree(tree, os);
            }
            if (saveReportWithPlan.isSelected()) {
                writeReport(new File(first.getParentFile(), base + "_report.txt"));
            }
            if (replace.isSelected()) {
                openInJMeter(event, out, false);
            } else if (merge.isSelected()) {
                openInJMeter(event, out, true);
            } else {
                JOptionPane.showMessageDialog(this, "Saved:\n" + out.getAbsolutePath());
            }
            dispose();
        } catch (IOException | RuntimeException ex) {
            JOptionPane.showMessageDialog(this, "Import failed: " + ex.getMessage(), "Import error",
                    JOptionPane.ERROR_MESSAGE);
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(this, "Import failed: " + ex.getMessage(), "Import error",
                    JOptionPane.ERROR_MESSAGE);
        }
    }

    /** Load.loadProjectFile is package-private in some JMeter versions, so call it reflectively. */
    static void openInJMeter(ActionEvent e, File f, boolean merge) throws Exception {
        for (Method m : Load.class.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("loadProjectFile") && p.length >= 3
                    && p[0] == ActionEvent.class && p[1] == File.class && p[2] == boolean.class) {
                m.setAccessible(true);
                Object[] args = new Object[p.length];
                args[0] = e;
                args[1] = f;
                args[2] = merge;
                for (int i = 3; i < p.length; i++) {
                    args[i] = p[i] == boolean.class ? Boolean.TRUE : null;
                }
                m.invoke(null, args);
                return;
            }
        }
        throw new IllegalStateException("Could not open the plan in the GUI. The file was saved at " + f);
    }

    static Component mainFrame() {
        return GuiPackage.getInstance().getMainFrame();
    }
}
