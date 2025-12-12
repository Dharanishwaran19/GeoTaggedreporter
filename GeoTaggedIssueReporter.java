/*
 GeoTaggedIssueReporterStaticMap.java
 Single-file Swing app for Geo-Tagged Issue Reporting System using Google Static Maps (no external map jars).

 Requirements:
  - mysql-connector-j-8.0.33.jar in lib/
  - Java 8+
  - MySQL (XAMPP) running on localhost:3306

 Features:
  - Auto creates DB geotagdb and tables
  - Admin (seeded) and Citizen roles (register)
  - Login with role selection
  - Citizen: report issue (title,desc,priority,lat,lon,attachment), preview map, view own issues, open attachments, view history
  - Admin: view all issues, assign employee, change status, delete, manage employees, view history, export CSV, preview map for an issue
  - Attachments saved to attachments/
  - Passwords stored as SHA-256 hashes
*/
import java.net.URI;
import java.awt.Desktop;
import java.net.URL;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.filechooser.FileNameExtensionFilter;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.awt.event.*;
import java.io.*;
import java.net.URL;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.text.SimpleDateFormat;

public class GeoTaggedIssueReporterStaticMap extends JFrame {
    // ---------- DB config (edit DB_PASS if your root has a password) ----------
    private static final String DB_URL_ROOT = "jdbc:mysql://localhost:3306/?useSSL=false&serverTimezone=UTC";
    private static final String DB_URL = "jdbc:mysql://localhost:3306/geotagdb?useSSL=false&serverTimezone=UTC";
    private static final String DB_USER = "root";
    private static String DB_PASS = "1470@cse"; // change if needed or pass as CLI arg

    private static final String ATTACH_DIR = "attachments";

    // UI & state
    private CardLayout cards;
    private JPanel mainCards;

    private JTextField loginUser;
    private JPasswordField loginPass;
    private JComboBox<String> loginRole;

    private JTextField regUser, regDisplay;
    private JPasswordField regPass;

    // Citizen report fields
    private JTextField rptTitle, rptLat, rptLon;
    private JTextArea rptDesc;
    private JComboBox<String> rptPriority;
    private JLabel rptAttachLabel;
    private File rptAttachFile;

    // Models/tables
    private DefaultTableModel myIssuesModel;
    private DefaultTableModel adminIssuesModel;
    private DefaultTableModel employeesModel;

    // Logged-in
    private Integer loggedUserId = null;
    private String loggedUsername = null;
    private String loggedUserRole = null;

    public GeoTaggedIssueReporterStaticMap() {
        setTitle("Geo-Tagged Issue Reporter (Static Map)");
        setSize(1000, 700);
        setLocationRelativeTo(null);
        setDefaultCloseOperation(EXIT_ON_CLOSE);

        // create attachments folder
        try { Files.createDirectories(Paths.get(ATTACH_DIR)); } catch (IOException ignored) {}

        // ensure JDBC driver
        try { Class.forName("com.mysql.cj.jdbc.Driver"); } catch (ClassNotFoundException e) {
            JOptionPane.showMessageDialog(null, "MySQL JDBC driver not found. Put mysql-connector jar in lib/ and include in classpath.", "Error", JOptionPane.ERROR_MESSAGE);
            System.exit(1);
        }

        // create database and tables
        setupDatabase();

        initUI();
        setVisible(true);
    }

    // ---------------- DB setup ----------------
    private Connection rootConn() throws SQLException {
        return DriverManager.getConnection(DB_URL_ROOT, DB_USER, DB_PASS);
    }

    private Connection conn() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASS);
    }

    private void setupDatabase() {
        try (Connection r = rootConn(); Statement rs = r.createStatement()) {
            rs.executeUpdate("CREATE DATABASE IF NOT EXISTS geotagdb CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
        } catch (SQLException ex) {
            showError("Can't create database: " + ex.getMessage());
            return;
        }

        try (Connection c = conn(); Statement st = c.createStatement()) {
            // users
            st.executeUpdate("CREATE TABLE IF NOT EXISTS users (" +
                    "id INT AUTO_INCREMENT PRIMARY KEY," +
                    "username VARCHAR(100) UNIQUE NOT NULL," +
                    "password_hash VARCHAR(255) NOT NULL," +
                    "display_name VARCHAR(150)," +
                    "role ENUM('citizen','admin') DEFAULT 'citizen'," +
                    "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP" +
                    ") ENGINE=InnoDB");

            // employees
            st.executeUpdate("CREATE TABLE IF NOT EXISTS employees (" +
                    "id INT AUTO_INCREMENT PRIMARY KEY," +
                    "name VARCHAR(150) NOT NULL," +
                    "phone VARCHAR(50)," +
                    "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP" +
                    ") ENGINE=InnoDB");

            // issues
            st.executeUpdate("CREATE TABLE IF NOT EXISTS issues (" +
                    "id INT AUTO_INCREMENT PRIMARY KEY," +
                    "title VARCHAR(255) NOT NULL," +
                    "description TEXT," +
                    "priority ENUM('Low','Medium','High') DEFAULT 'Medium'," +
                    "status ENUM('Pending','Assigned','In Progress','Resolved','Closed') DEFAULT 'Pending'," +
                    "latitude DOUBLE," +
                    "longitude DOUBLE," +
                    "reporter_id INT," +
                    "assigned_employee_id INT," +
                    "attachment_path VARCHAR(500)," +
                    "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP," +
                    "updated_at TIMESTAMP NULL," +
                    "FOREIGN KEY (reporter_id) REFERENCES users(id) ON DELETE SET NULL," +
                    "FOREIGN KEY (assigned_employee_id) REFERENCES employees(id) ON DELETE SET NULL" +
                    ") ENGINE=InnoDB");

            // history
            st.executeUpdate("CREATE TABLE IF NOT EXISTS issue_history (" +
                    "id INT AUTO_INCREMENT PRIMARY KEY," +
                    "issue_id INT NOT NULL," +
                    "action VARCHAR(120) NOT NULL," +
                    "actor_type ENUM('admin','citizen','employee','system') DEFAULT 'system'," +
                    "actor_id INT NULL," +
                    "note TEXT," +
                    "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP," +
                    "FOREIGN KEY (issue_id) REFERENCES issues(id) ON DELETE CASCADE" +
                    ") ENGINE=InnoDB");

            // seed admin if missing: admin / Admin@123
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM users WHERE username = ?")) {
                ps.setString(1, "admin");
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        try (PreparedStatement ins = c.prepareStatement("INSERT INTO users (username,password_hash,display_name,role) VALUES (?,?,?,?)")) {
                            ins.setString(1, "admin");
                            ins.setString(2, sha256("Admin@123"));
                            ins.setString(3, "Administrator");
                            ins.setString(4, "admin");
                            ins.executeUpdate();
                        }
                    }
                }
            }

            // seed employees if none
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM employees LIMIT 1");
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    try (PreparedStatement ins = c.prepareStatement("INSERT INTO employees (name,phone) VALUES (?,?)")) {
                        ins.setString(1, "Kumar"); ins.setString(2, "9876543210"); ins.executeUpdate();
                        ins.setString(1, "Mani"); ins.setString(2, "9876501234"); ins.executeUpdate();
                        ins.setString(1, "Ravi"); ins.setString(2, "9845123456"); ins.executeUpdate();
                    }
                }
            }

        } catch (SQLException ex) {
            showError("DB setup failed: " + ex.getMessage());
        }
    }

    // ---------------- UI ----------------
    private void initUI() {
        cards = new CardLayout();
        mainCards = new JPanel(cards);

        mainCards.add(buildWelcome(), "welcome");
        mainCards.add(buildLogin(), "login");
        mainCards.add(buildRegister(), "register");
        mainCards.add(buildCitizen(), "citizen");
        mainCards.add(buildAdmin(), "admin");

        add(mainCards);
        cards.show(mainCards, "welcome");
    }

    private JPanel buildWelcome() {
        JPanel p = new JPanel(new BorderLayout());
        JLabel lbl = new JLabel("Geo-Tagged Issue Reporter", SwingConstants.CENTER);
        lbl.setFont(new Font("SansSerif", Font.BOLD, 24));
        p.add(lbl, BorderLayout.NORTH);

        JPanel c = new JPanel();
        JButton bLogin = new JButton("Login");
        JButton bReg = new JButton("Register (Citizen)");
        JButton bExit = new JButton("Exit");
        c.add(bLogin); c.add(bReg); c.add(bExit);
        p.add(c, BorderLayout.CENTER);

        bLogin.addActionListener(e -> cards.show(mainCards, "login"));
        bReg.addActionListener(e -> cards.show(mainCards, "register"));
        bExit.addActionListener(e -> System.exit(0));
        p.setBorder(new EmptyBorder(60,60,60,60));
        return p;
    }

    private JPanel buildLogin() {
        JPanel p = new JPanel(new GridBagLayout());
        GridBagConstraints gc = new GridBagConstraints(); gc.insets = new Insets(8,8,8,8);

        JLabel h = new JLabel("Login"); h.setFont(new Font("SansSerif", Font.BOLD, 18));
        gc.gridx=0; gc.gridy=0; gc.gridwidth=2; p.add(h,gc); gc.gridwidth=1;

        gc.gridy=1; p.add(new JLabel("Username:"), gc);
        loginUser = new JTextField(16); gc.gridx=1; p.add(loginUser, gc);

        gc.gridx=0; gc.gridy=2; p.add(new JLabel("Password:"), gc);
        loginPass = new JPasswordField(16); gc.gridx=1; p.add(loginPass, gc);

        gc.gridx=0; gc.gridy=3; p.add(new JLabel("Role:"), gc);
        loginRole = new JComboBox<>(new String[]{"Admin","Citizen"}); gc.gridx=1; p.add(loginRole, gc);

        JPanel btns = new JPanel();
        JButton bLogin = new JButton("Login"), bBack = new JButton("Back");
        btns.add(bLogin); btns.add(bBack);
        gc.gridx=0; gc.gridy=4; gc.gridwidth=2; p.add(btns,gc); gc.gridwidth=1;

        bLogin.addActionListener(e -> doLogin());
        bBack.addActionListener(e -> cards.show(mainCards, "welcome"));

        p.setBorder(new EmptyBorder(20,60,20,60));
        return p;
    }

    private void doLogin() {
        String user = loginUser.getText().trim();
        String pass = new String(loginPass.getPassword());
        String role = (loginRole.getSelectedItem()!=null) ? loginRole.getSelectedItem().toString().toLowerCase() : "citizen";

        if (user.isEmpty() || pass.isEmpty()) { showError("Enter credentials"); return; }

        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("SELECT id,display_name FROM users WHERE username=? AND password_hash=? AND role=?")) {
            ps.setString(1, user);
            ps.setString(2, sha256(pass));
            ps.setString(3, role);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    loggedUserId = rs.getInt("id");
                    loggedUsername = user;
                    loggedUserRole = role;
                    if ("admin".equals(role)) {
                        refreshEmployees();
                        refreshAdminIssues();
                        cards.show(mainCards, "admin");
                    } else {
                        refreshMyIssues();
                        cards.show(mainCards, "citizen");
                    }
                } else {
                    showError("Invalid username/password/role.");
                }
            }
        } catch (SQLException ex) { showError("Login error: " + ex.getMessage()); }
    }

    private JPanel buildRegister() {
        JPanel p = new JPanel(new GridBagLayout());
        GridBagConstraints gc = new GridBagConstraints(); gc.insets = new Insets(8,8,8,8);

        JLabel h = new JLabel("Citizen Registration"); h.setFont(new Font("SansSerif", Font.BOLD, 18));
        gc.gridx=0; gc.gridy=0; gc.gridwidth=2; p.add(h,gc); gc.gridwidth=1;

        gc.gridy=1; p.add(new JLabel("District name:"), gc);
        regDisplay = new JTextField(16); gc.gridx=1; p.add(regDisplay, gc);

        gc.gridx=0; gc.gridy=2; p.add(new JLabel("Username:"), gc);
        regUser = new JTextField(16); gc.gridx=1; p.add(regUser, gc);

        gc.gridx=0; gc.gridy=3; p.add(new JLabel("Password:"), gc);
        regPass = new JPasswordField(16); gc.gridx=1; p.add(regPass, gc);

        JPanel btns = new JPanel();
        JButton bReg = new JButton("Register"), bBack = new JButton("Back");
        btns.add(bReg); btns.add(bBack);
        gc.gridx=0; gc.gridy=4; gc.gridwidth=2; p.add(btns,gc); gc.gridwidth=1;

        bReg.addActionListener(e -> doRegister());
        bBack.addActionListener(e -> cards.show(mainCards, "welcome"));

        p.setBorder(new EmptyBorder(20,60,20,60));
        return p;
    }

    private void doRegister() {
        String username = regUser.getText().trim();
        String display = regDisplay.getText().trim();
        String pass = new String(regPass.getPassword());
        if (username.isEmpty() || pass.isEmpty()) { showError("Username and password required"); return; }

        try (Connection c = conn();
             PreparedStatement ch = c.prepareStatement("SELECT id FROM users WHERE username = ?")) {
            ch.setString(1, username);
            try (ResultSet rs = ch.executeQuery()) { if (rs.next()) { showError("Username taken"); return; } }
            try (PreparedStatement ins = c.prepareStatement("INSERT INTO users (username,password_hash,display_name,role) VALUES (?,?,?,?)")) {
                ins.setString(1, username);
                ins.setString(2, sha256(pass));
                ins.setString(3, display.isEmpty() ? username : display);
                ins.setString(4, "citizen");
                ins.executeUpdate();
            }
            JOptionPane.showMessageDialog(this, "Registered. Login now.");
            cards.show(mainCards, "login");
        } catch (SQLException ex) { showError("Register failed: " + ex.getMessage()); }
    }

    // ---------------- Citizen UI ----------------
    private JPanel buildCitizen() {
        JPanel p = new JPanel(new BorderLayout());

        JPanel top = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JLabel title = new JLabel("Citizen Dashboard"); title.setFont(new Font("SansSerif", Font.BOLD, 16));
        //JButton btnMapPreview = new JButton("Preview Map (lat/lon)");
        JButton btnLogout = new JButton("Logout");
        top.add(title); //top.add(btnMapPreview);
         top.add(btnLogout);
        p.add(top, BorderLayout.NORTH);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
        split.setResizeWeight(0.45);

        // report form left
        JPanel form = new JPanel(new GridBagLayout());
        GridBagConstraints gc = new GridBagConstraints(); gc.insets = new Insets(6,6,6,6);

        gc.gridx=0; gc.gridy=0; form.add(new JLabel("Title:"), gc);
        rptTitle = new JTextField(18); gc.gridx=1; form.add(rptTitle, gc);

        gc.gridx=0; gc.gridy=1; form.add(new JLabel("Description:"), gc);
        rptDesc = new JTextArea(6,20); rptDesc.setLineWrap(true); rptDesc.setWrapStyleWord(true);
        gc.gridx=1; form.add(new JScrollPane(rptDesc), gc);

        gc.gridx=0; gc.gridy=2; form.add(new JLabel("Priority:"), gc);
        rptPriority = new JComboBox<>(new String[]{"Low","Medium","High"}); gc.gridx=1; form.add(rptPriority, gc);

        gc.gridx=0; gc.gridy=3; form.add(new JLabel("Latitude:"), gc);
        rptLat = new JTextField(12); gc.gridx=1; form.add(rptLat, gc);

        gc.gridx=0; gc.gridy=4; form.add(new JLabel("Longitude:"), gc);
        rptLon = new JTextField(12); gc.gridx=1; form.add(rptLon, gc);

        gc.gridx=0; gc.gridy=5; form.add(new JLabel("Attachment:"), gc);
        JPanel attachRow = new JPanel(new FlowLayout(FlowLayout.LEFT));
        rptAttachLabel = new JLabel("No file chosen");
        JButton choose = new JButton("Choose...");
        attachRow.add(rptAttachLabel); attachRow.add(choose);
        gc.gridx=1; form.add(attachRow, gc);

        gc.gridx=1; gc.gridy=6;
        JButton btnSubmit = new JButton("Submit Issue");
        form.add(btnSubmit, gc);

        choose.addActionListener(e -> {
            JFileChooser fc = new JFileChooser();
            fc.setFileFilter(new FileNameExtensionFilter("Images / PDFs", "jpg","jpeg","png","pdf","gif"));
            if (fc.showOpenDialog(this) == JFileChooser.APPROVE_OPTION) {
                rptAttachFile = fc.getSelectedFile();
                rptAttachLabel.setText(rptAttachFile.getName());
            }
        });

        btnSubmit.addActionListener(e -> submitIssue());

        /*btnMapPreview.addActionListener(e -> {
            String latS = rptLat.getText().trim(), lonS = rptLon.getText().trim();
            if (latS.isEmpty() || lonS.isEmpty()) { showError("Enter lat and lon first to preview map"); return; }
            try {
                double lat = Double.parseDouble(latS), lon = Double.parseDouble(lonS);
                showStaticMap(lat, lon, "Preview - Report Location");
            } catch (NumberFormatException ex) { showError("Invalid coordinates"); }
        });*/

        // right - my issues
        myIssuesModel = new DefaultTableModel(new String[]{"ID","Title","Priority","Status","Lat","Lon","Assigned","Created"}, 0) {
            public boolean isCellEditable(int r,int c){return false;}
        };
        JTable myTable = new JTable(myIssuesModel);
        JScrollPane myScroll = new JScrollPane(myTable);
        JPanel right = new JPanel(new BorderLayout());
        right.add(new JLabel("My Issues"), BorderLayout.NORTH);
        right.add(myScroll, BorderLayout.CENTER);
        JPanel myBtns = new JPanel();
        JButton refresh = new JButton("Refresh"), openAttach = new JButton("Open Attachment"), viewHistory = new JButton("View History"), showMap = new JButton("Show Map");
        myBtns.add(refresh); myBtns.add(openAttach); myBtns.add(viewHistory); myBtns.add(showMap);
        right.add(myBtns, BorderLayout.SOUTH);

        refresh.addActionListener(e -> refreshMyIssues());
        openAttach.addActionListener(e -> {
            int r = myTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; }
            openAttachment((Integer) myIssuesModel.getValueAt(r,0));
        });
        viewHistory.addActionListener(e -> { int r = myTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; } showHistory((Integer) myIssuesModel.getValueAt(r,0)); });
        showMap.addActionListener(e -> {
            int r = myTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; }
            Object latO = myIssuesModel.getValueAt(r,4), lonO = myIssuesModel.getValueAt(r,5);
            if (latO==null || lonO==null) { showError("No coordinates for this issue"); return; }
            double lat = Double.parseDouble(latO.toString()), lon = Double.parseDouble(lonO.toString());
            showStaticMap(lat, lon, "Map - Issue ID " + myIssuesModel.getValueAt(r,0));
        });

        split.setLeftComponent(form);
        split.setRightComponent(right);
        p.add(split, BorderLayout.CENTER);

        btnLogout.addActionListener(e -> { logout(); cards.show(mainCards, "login"); });

        return p;
    }

    private void submitIssue() {
        String title = rptTitle.getText().trim(), desc = rptDesc.getText().trim();
        String pr = (String) rptPriority.getSelectedItem();
        String latS = rptLat.getText().trim(), lonS = rptLon.getText().trim();
        if (title.isEmpty() || desc.isEmpty() || latS.isEmpty() || lonS.isEmpty()) { showError("Fill Title, Description, Latitude and Longitude"); return; }
        double lat, lon;
        try { lat = Double.parseDouble(latS); lon = Double.parseDouble(lonS); } catch (NumberFormatException ex) { showError("Invalid coordinates"); return; }

        String stored = null;
        if (rptAttachFile != null && rptAttachFile.exists()) {
            try {
                String fname = System.currentTimeMillis() + "_" + rptAttachFile.getName();
                Path dst = Paths.get(ATTACH_DIR, fname);
                Files.copy(rptAttachFile.toPath(), dst, StandardCopyOption.REPLACE_EXISTING);
                stored = dst.toString();
            } catch (IOException ioe) { showError("Attachment save failed: " + ioe.getMessage()); return; }
        }

        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("INSERT INTO issues (title,description,priority,status,latitude,longitude,reporter_id,assigned_employee_id,attachment_path) VALUES (?,?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, title); ps.setString(2, desc); ps.setString(3, pr);
            ps.setString(4, "Pending"); ps.setObject(5, lat); ps.setObject(6, lon);
            ps.setObject(7, loggedUserId); ps.setNull(8, Types.INTEGER); ps.setString(9, stored);
            ps.executeUpdate();
            try (ResultSet k = ps.getGeneratedKeys()) { if (k.next()) logHistory(k.getInt(1), "created", "citizen", loggedUserId, "Created issue"); }
            JOptionPane.showMessageDialog(this, "Issue submitted.");
            // clear
            rptTitle.setText(""); rptDesc.setText(""); rptLat.setText(""); rptLon.setText(""); rptAttachLabel.setText("No file chosen"); rptAttachFile = null;
            refreshMyIssues();
        } catch (SQLException ex) { showError("Submit failed: " + ex.getMessage()); }
    }

    private void refreshMyIssues() {
        myIssuesModel.setRowCount(0);
        if (loggedUserId == null) return;
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("SELECT i.id,i.title,i.priority,i.status,i.latitude,i.longitude,e.name AS emp,i.created_at FROM issues i LEFT JOIN employees e ON i.assigned_employee_id=e.id WHERE i.reporter_id=? ORDER BY i.created_at DESC")) {
            ps.setInt(1, loggedUserId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    myIssuesModel.addRow(new Object[]{
                            rs.getInt("id"),
                            rs.getString("title"),
                            rs.getString("priority"),
                            rs.getString("status"),
                            rs.getObject("latitude"),
                            rs.getObject("longitude"),
                            rs.getString("emp"),
                            rs.getTimestamp("created_at")
                    });
                }
            }
        } catch (SQLException ex) { showError("Load failed: " + ex.getMessage()); }
    }

    private void openAttachment(int issueId) {
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("SELECT attachment_path FROM issues WHERE id=?")) {
            ps.setInt(1, issueId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String p = rs.getString(1);
                    if (p == null || p.isEmpty()) { showError("No attachment"); return; }
                    Desktop.getDesktop().open(new File(p));
                } else showError("Issue not found");
            }
        } catch (Exception ex) { showError("Open attachment failed: " + ex.getMessage()); }
    }

    private void showHistory(int issueId) {
        StringBuilder sb = new StringBuilder();
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("SELECT action,actor_type,actor_id,note,created_at FROM issue_history WHERE issue_id=? ORDER BY created_at ASC")) {
            ps.setInt(1, issueId);
            try (ResultSet rs = ps.executeQuery()) {
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                while (rs.next()) {
                    sb.append("[").append(rs.getTimestamp("created_at")!=null ? sdf.format(rs.getTimestamp("created_at")) : "").append("] ");
                    sb.append(rs.getString("actor_type")).append(" - ").append(rs.getString("action"));
                    if (rs.getString("note") != null) sb.append(" : ").append(rs.getString("note"));
                    sb.append("\n");
                }
            }
        } catch (SQLException ex) { showError("History failed: " + ex.getMessage()); return; }
        JTextArea ta = new JTextArea(sb.toString());
        ta.setEditable(false);
        JOptionPane.showMessageDialog(this, new JScrollPane(ta), "Issue History", JOptionPane.INFORMATION_MESSAGE);
    }

    // ---------------- Admin UI ----------------
    private JPanel buildAdmin() {
        JPanel p = new JPanel(new BorderLayout());
        JPanel top = new JPanel(new FlowLayout(FlowLayout.RIGHT));
        JLabel title = new JLabel("Admin Dashboard"); title.setFont(new Font("SansSerif", Font.BOLD, 16));
        JButton btnShowMap = new JButton("Show Map for Selected"); JButton btnLogout = new JButton("Logout");
        top.add(title); top.add(btnShowMap); top.add(btnLogout);
        p.add(top, BorderLayout.NORTH);

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
        split.setResizeWeight(0.7);

        adminIssuesModel = new DefaultTableModel(new String[]{"ID","Title","Reporter","Priority","Status","Lat","Lon","Assigned","Created"}, 0) {
            public boolean isCellEditable(int r,int c){ return false; }
        };
        JTable adminTable = new JTable(adminIssuesModel);
        JScrollPane leftScroll = new JScrollPane(adminTable);
        JPanel left = new JPanel(new BorderLayout());
        left.add(new JLabel("All Issues"), BorderLayout.NORTH);
        left.add(leftScroll, BorderLayout.CENTER);

        JPanel ctrl = new JPanel();
        JComboBox<String> empCombo = new JComboBox<>();
        JButton btnAssign = new JButton("Assign"); JButton btnChangeStatus = new JButton("Change Status"); JButton btnDelete = new JButton("Delete");
        JButton btnExport = new JButton("Export CSV"); JButton btnHistory = new JButton("View History"); JButton btnOpenAttach = new JButton("Open Attachment");
        ctrl.add(new JLabel("Employee:")); ctrl.add(empCombo);
        ctrl.add(btnAssign); ctrl.add(btnChangeStatus); ctrl.add(btnDelete); ctrl.add(btnExport); ctrl.add(btnHistory); ctrl.add(btnOpenAttach);
        left.add(ctrl, BorderLayout.SOUTH);

        // right - employees
        employeesModel = new DefaultTableModel(new String[]{"ID","Name","Phone","Created"}, 0) {
            public boolean isCellEditable(int r,int c){ return false; }
        };
        JTable empTable = new JTable(employeesModel);
        JScrollPane rightScroll = new JScrollPane(empTable);
        JPanel right = new JPanel(new BorderLayout());
        right.add(new JLabel("Employees"), BorderLayout.NORTH);
        right.add(rightScroll, BorderLayout.CENTER);

        JPanel empForm = new JPanel();
        JTextField eName = new JTextField(12), ePhone = new JTextField(10);
        JButton btnAddEmp = new JButton("Add Employee");
        empForm.add(new JLabel("Name:")); empForm.add(eName); empForm.add(new JLabel("Phone:")); empForm.add(ePhone); empForm.add(btnAddEmp);
        right.add(empForm, BorderLayout.SOUTH);

        split.setLeftComponent(left);
        split.setRightComponent(right);
        p.add(split, BorderLayout.CENTER);

        // actions
        btnAddEmp.addActionListener(e -> {
            String name = eName.getText().trim(), phone = ePhone.getText().trim();
            if (name.isEmpty()) { showError("Employee name required"); return; }
            try (Connection c = conn(); PreparedStatement ps = c.prepareStatement("INSERT INTO employees (name,phone) VALUES (?,?)")) {
                ps.setString(1, name); ps.setString(2, phone); ps.executeUpdate();
                eName.setText(""); ePhone.setText("");
                refreshEmployees();
                refreshAdminIssues();
                populateEmployeeCombo(empCombo);
                JOptionPane.showMessageDialog(this, "Added employee");
            } catch (SQLException ex) { showError("Add emp failed: " + ex.getMessage()); }
        });

        populateEmployeeCombo(empCombo);
        refreshEmployees();
        refreshAdminIssues();

        btnAssign.addActionListener(e -> {
            int r = adminTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; }
            int issueId = (Integer) adminIssuesModel.getValueAt(r,0);
            String emp = (String) empCombo.getSelectedItem(); if (emp==null) { showError("Select emp"); return; }
            int empId = Integer.parseInt(emp.split(":")[0]);
            assignEmployee(issueId, empId);
            refreshAdminIssues();
        });

        btnChangeStatus.addActionListener(e -> {
            int r = adminTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; }
            int issueId = (Integer) adminIssuesModel.getValueAt(r,0);
            String status = (String) JOptionPane.showInputDialog(this, "Choose status", "Status", JOptionPane.PLAIN_MESSAGE, null, new String[]{"Pending","Assigned","In Progress","Resolved","Closed"}, "Assigned");
            if (status != null) { changeStatus(issueId, status); refreshAdminIssues(); }
        });

        btnDelete.addActionListener(e -> {
            int r = adminTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; }
            int issueId = (Integer) adminIssuesModel.getValueAt(r,0);
            if (JOptionPane.showConfirmDialog(this, "Delete issue " + issueId + "?", "Confirm", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION) {
                deleteIssue(issueId); refreshAdminIssues();
            }
        });

        btnExport.addActionListener(e -> exportCSV());

        btnHistory.addActionListener(e -> {
            int r = adminTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; }
            showHistory((Integer) adminIssuesModel.getValueAt(r,0));
        });

        btnOpenAttach.addActionListener(e -> {
            int r = adminTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; }
            openAttachment((Integer) adminIssuesModel.getValueAt(r,0));
        });

        btnShowMap.addActionListener(e -> {
            int r = adminTable.getSelectedRow(); if (r==-1) { showError("Select issue"); return; }
            Object latO = adminIssuesModel.getValueAt(r,5), lonO = adminIssuesModel.getValueAt(r,6);
            if (latO == null || lonO == null) { showError("No coordinates"); return; }
            double lat = Double.parseDouble(latO.toString()), lon = Double.parseDouble(lonO.toString());
            showStaticMap(lat, lon, "Map - Issue " + adminIssuesModel.getValueAt(r,0));
        });

        btnLogout.addActionListener(e -> { logout(); cards.show(mainCards, "login"); });

        return p;
    }

    private void populateEmployeeCombo(JComboBox<String> combo) {
        combo.removeAllItems();
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("SELECT id,name FROM employees ORDER BY name");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) combo.addItem(rs.getInt(1) + ":" + rs.getString(2));
        } catch (SQLException ignored) {}
    }

    private void refreshEmployees() {
        employeesModel.setRowCount(0);
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("SELECT id,name,phone,created_at FROM employees ORDER BY name");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) employeesModel.addRow(new Object[]{rs.getInt(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4)});
        } catch (SQLException ignored) {}
    }

    private void refreshAdminIssues() {
        adminIssuesModel.setRowCount(0);
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("SELECT i.id,i.title,u.display_name AS reporter,i.priority,i.status,i.latitude,i.longitude,e.name AS emp,i.created_at FROM issues i LEFT JOIN users u ON i.reporter_id=u.id LEFT JOIN employees e ON i.assigned_employee_id=e.id ORDER BY i.created_at DESC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                adminIssuesModel.addRow(new Object[]{
                        rs.getInt("id"),
                        rs.getString("title"),
                        rs.getString("reporter"),
                        rs.getString("priority"),
                        rs.getString("status"),
                        rs.getObject("latitude"),
                        rs.getObject("longitude"),
                        rs.getString("emp"),
                        rs.getTimestamp("created_at")
                });
            }
        } catch (SQLException ex) { showError("Load issues failed: " + ex.getMessage()); }
    }

    private void assignEmployee(int issueId, int empId) {
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("UPDATE issues SET assigned_employee_id=?, status='Assigned', updated_at=CURRENT_TIMESTAMP WHERE id=?")) {
            ps.setInt(1, empId); ps.setInt(2, issueId); ps.executeUpdate();
            logHistory(issueId, "assigned", "admin", null, "Assigned to employee " + empId);
            JOptionPane.showMessageDialog(this, "Assigned.");
        } catch (SQLException ex) { showError("Assign failed: " + ex.getMessage()); }
    }

    private void changeStatus(int issueId, String status) {
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("UPDATE issues SET status=?, updated_at=CURRENT_TIMESTAMP WHERE id=?")) {
            ps.setString(1, status); ps.setInt(2, issueId); ps.executeUpdate();
            logHistory(issueId, "status_change", "admin", null, "Changed to " + status);
            JOptionPane.showMessageDialog(this, "Status updated.");
        } catch (SQLException ex) { showError("Status failed: " + ex.getMessage()); }
    }

    private void deleteIssue(int issueId) {
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("DELETE FROM issues WHERE id=?")) {
            ps.setInt(1, issueId); ps.executeUpdate();
            JOptionPane.showMessageDialog(this, "Deleted.");
        } catch (SQLException ex) { showError("Delete failed: " + ex.getMessage()); }
    }

    private void exportCSV() {
        JFileChooser fc = new JFileChooser();
        if (fc.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;
        File f = fc.getSelectedFile();
        if (!f.getName().toLowerCase().endsWith(".csv")) f = new File(f.getAbsolutePath()+".csv");
        try (PrintWriter pw = new PrintWriter(new FileWriter(f));
             Connection c = conn();
             PreparedStatement ps = c.prepareStatement("SELECT i.id,i.title,u.display_name AS reporter,i.priority,i.status,i.latitude,i.longitude,e.name AS emp,i.created_at FROM issues i LEFT JOIN users u ON i.reporter_id=u.id LEFT JOIN employees e ON i.assigned_employee_id=e.id ORDER BY i.created_at DESC");
             ResultSet rs = ps.executeQuery()) {
            pw.println("ID,Title,Reporter,Priority,Status,Latitude,Longitude,Assigned,CreatedAt");
            while (rs.next()) {
                String line = String.format("%d,%s,%s,%s,%s,%s,%s,%s,%s",
                        rs.getInt("id"),
                        csvSafe(rs.getString("title")),
                        csvSafe(rs.getString("reporter")),
                        rs.getString("priority"),
                        rs.getString("status"),
                        rs.getObject("latitude"),
                        rs.getObject("longitude"),
                        csvSafe(rs.getString("emp")),
                        rs.getTimestamp("created_at")
                );
                pw.println(line);
            }
            JOptionPane.showMessageDialog(this, "Exported to " + f.getAbsolutePath());
        } catch (Exception ex) { showError("Export failed: " + ex.getMessage()); }
    }

    private String csvSafe(String s) {
        if (s==null) return "";
        String o = s.replace("\"","\"\"");
        if (o.contains(",")||o.contains("\n")) o = "\"" + o + "\"";
        return o;
    }

    // ---------------- History ----------------
    private void logHistory(int issueId, String action, String actorType, Integer actorId, String note) {
        try (Connection c = conn();
             PreparedStatement ps = c.prepareStatement("INSERT INTO issue_history (issue_id,action,actor_type,actor_id,note) VALUES (?,?,?,?,?)")) {
            ps.setInt(1, issueId); ps.setString(2, action); ps.setString(3, actorType);
            if (actorId!=null) ps.setInt(4, actorId); else ps.setNull(4, Types.INTEGER);
            ps.setString(5, note); ps.executeUpdate();
        } catch (SQLException ignored) {}
    }

    // ---------------- Map (static) ----------------
    // Show Google Static Map image in a dialog (no API key)
   private void showStaticMap(double lat, double lon, String title) {
    try {
        String url = String.format(
                "https://www.google.com/maps/search/?api=1&query=%f,%f",
                lat, lon
        );

        if (Desktop.isDesktopSupported()) {
            Desktop.getDesktop().browse(new URI(url));
        } else {
            showError("Opening map is not supported on this platform.");
        }

    } catch (Exception ex) {
        showError("Failed to open map: " + ex.getMessage());
    }
}




    // ---------------- Utilities ----------------
    private void logout() {
        loggedUserId = null; loggedUsername = null; loggedUserRole = null;
        loginUser.setText(""); loginPass.setText("");
    }

    private static void showError(String msg) {
        JOptionPane.showMessageDialog(null, msg, "Error", JOptionPane.ERROR_MESSAGE);
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = md.digest(s.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte x : b) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) { throw new RuntimeException(e); }
    }

    // ---------------- main ----------------
    public static void main(String[] args) {
        // allow passing DB password as arg
        if (args.length > 0) DB_PASS = args[0];
        SwingUtilities.invokeLater(() -> new GeoTaggedIssueReporterStaticMap());
    }
}