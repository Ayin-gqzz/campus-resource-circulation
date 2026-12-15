package edu.campus.circulation.ui;

import edu.campus.circulation.web.RemoteCampusClient;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import javax.swing.*;
import static edu.campus.circulation.ui.DemoStyle.*;

public final class DesktopLogin extends JFrame {
    private final JTextField username = new JTextField(24);
    private final JPasswordField secret = new JPasswordField(24);
    private final JTextField address = new JTextField(
            System.getProperty("campus.server.url", "http://10.102.65.253:8080"), 24);
    private final JPanel accountField = input("用户名", username);
    private final JLabel secretLabel = label("密码", 13, true, TEXT);
    private final JTextArea feedback = new JTextArea(2, 22);
    private final JLabel formTitle = label("登录校园循环", 24, true, FOREST);
    private final Button accountTab = new Button("个人账号", Role.PRIMARY);
    private final Button demoTab = new Button("课堂演示", Role.SECONDARY);
    private final Button submit = new Button("登录", Role.PRIMARY);
    private boolean demo;

    public static void open() {
        DemoStyle.install();
        new DesktopLogin().setVisible(true);
    }

    private DesktopLogin() {
        super("校园循环 · 联网登录");
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setResizable(false);

        JPanel content = new JPanel(new BorderLayout(18, 0));
        content.setBackground(CANVAS);
        content.setBorder(BorderFactory.createEmptyBorder(18, 18, 18, 18));
        content.add(brand(), BorderLayout.WEST);

        JPanel tabs = new JPanel(new GridLayout(1, 2, 8, 0));
        tabs.setOpaque(false);
        tabs.add(accountTab);
        tabs.add(demoTab);
        accountTab.addActionListener(event -> selectMode(false));
        demoTab.addActionListener(event -> selectMode(true));

        JPanel form = new Surface(SURFACE, LINE, 16);
        form.setLayout(new BoxLayout(form, BoxLayout.Y_AXIS));
        form.setBorder(BorderFactory.createEmptyBorder(23, 24, 16, 24));
        form.setMinimumSize(new Dimension(330, 0));
        JPanel secretField = input(secretLabel, secret);
        var reveal = new Button("显示", Role.SECONDARY);
        char mask = secret.getEchoChar();
        reveal.addActionListener(event -> {
            boolean show = secret.getEchoChar() != 0;
            secret.setEchoChar(show ? (char) 0 : mask);
            reveal.setText(show ? "隐藏" : "显示");
        });
        accountTab.addActionListener(event -> { secret.setEchoChar(mask); reveal.setText("显示"); });
        demoTab.addActionListener(event -> { secret.setEchoChar(mask); reveal.setText("显示"); });
        secretField.add(reveal, BorderLayout.EAST);
        JPanel serverField = input("服务器地址", address);
        serverField.setVisible(false);
        var settings = new Button("服务器设置 ▸", Role.SECONDARY);
        settings.addActionListener(event -> {
            boolean expanded = !serverField.isVisible();
            serverField.setVisible(expanded);
            settings.setText(expanded ? "服务器设置 ▾" : "服务器设置 ▸");
            pack();
        });
        submit.addActionListener(event -> connect());

        feedback.setEditable(false);
        feedback.setFocusable(false);
        feedback.setOpaque(false);
        feedback.setLineWrap(true);
        feedback.setWrapStyleWord(true);
        feedback.setForeground(DANGER);
        feedback.getAccessibleContext().setAccessibleName("登录状态");
        for (JComponent field : new JComponent[]{formTitle, tabs, accountField, secretField, submit, feedback, settings, serverField}) {
            field.setAlignmentX(LEFT_ALIGNMENT);
            form.add(field);
            form.add(Box.createVerticalStrut(8));
        }
        submit.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE, submit.getPreferredSize().height));
        content.add(form, BorderLayout.CENTER);
        setContentPane(content);
        getRootPane().setDefaultButton(submit);
        pack();
        setLocationRelativeTo(null);
    }

    private static JPanel brand() {
        var brand = new Banner();
        brand.setPreferredSize(new Dimension(290, 390));
        brand.setLayout(new BorderLayout());
        brand.setBorder(BorderFactory.createEmptyBorder(32, 28, 27, 28));
        var name = new JPanel();
        name.setLayout(new BoxLayout(name, BoxLayout.Y_AXIS));
        name.setOpaque(false);
        name.add(campusWordmark(17));
        name.add(Box.createVerticalStrut(10));
        name.add(label("华中师范大学", 14, true, ON_FOREST));
        name.add(Box.createVerticalStrut(15));
        name.add(label("校园循环", 38, true, Color.WHITE));
        name.add(Box.createVerticalStrut(9));
        name.add(label("校园闲置集市", 16, false, ON_FOREST));
        brand.add(name, BorderLayout.NORTH);
        brand.add(label("南湖校区  ·  桂子山校区", 13, false, ON_FOREST), BorderLayout.SOUTH);
        return brand;
    }

    private static JPanel input(String text, JTextField field) {
        return input(label(text, 13, true, TEXT), field);
    }

    private static JPanel input(JLabel caption, JTextField field) {
        DemoStyle.field(field);
        caption.setLabelFor(field);
        JPanel panel = new JPanel(new BorderLayout(0, 5));
        panel.setOpaque(false);
        panel.add(caption, BorderLayout.NORTH);
        panel.add(field, BorderLayout.CENTER);
        return panel;
    }

    private void selectMode(boolean demo) {
        if (this.demo == demo) return;
        this.demo = demo;
        accountTab.setRole(demo ? Role.SECONDARY : Role.PRIMARY);
        demoTab.setRole(demo ? Role.PRIMARY : Role.SECONDARY);
        accountField.setVisible(!demo);
        formTitle.setText(demo ? "进入课堂演示" : "登录校园循环");
        secretLabel.setText(demo ? "演示访问码" : "密码");
        submit.setText(demo ? "进入演示" : "登录");
        secret.setText("");
        feedback.setText(" ");
        pack();
        (demo ? secret : username).requestFocusInWindow();
    }

    private void connect() {
        String host = address.getText().strip();
        String name = demo ? "" : username.getText().strip();
        char[] password = secret.getPassword();
        if (host.isEmpty() || (!demo && name.isEmpty()) || password.length == 0) {
            Arrays.fill(password, '\0');
            feedback.setText(demo ? "请输入服务器地址和演示访问码。" : "请输入服务器地址、用户名和密码。");
            return;
        }
        setConnecting(true);
        new SwingWorker<RemoteCampusClient, Void>() {
            @Override protected RemoteCampusClient doInBackground() {
                try {
                    var client = new RemoteCampusClient(host);
                    client.login(name, new String(password));
                    return client;
                } finally {
                    Arrays.fill(password, '\0');
                }
            }

            @Override protected void done() {
                if (!isDisplayable()) return;
                try {
                    var client = get();
                    secret.setText("");
                    DemoWindow.openRemote(client, host, client.profiles(), client.actor());
                    dispose();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    feedback.setText("连接已中断。");
                    setConnecting(false);
                } catch (ExecutionException failure) {
                    feedback.setText(failure.getCause() instanceof IllegalArgumentException
                            ? failure.getCause().getMessage() : "连接失败，请稍后重试。");
                    setConnecting(false);
                    pack();
                }
            }
        }.execute();
    }

    private void setConnecting(boolean connecting) {
        for (JComponent field : new JComponent[]{username, secret, address, accountTab, demoTab, submit}) {
            field.setEnabled(!connecting);
        }
        submit.setText(connecting ? "正在连接…" : demo ? "进入演示" : "登录");
        if (connecting) feedback.setText(" ");
    }
}
