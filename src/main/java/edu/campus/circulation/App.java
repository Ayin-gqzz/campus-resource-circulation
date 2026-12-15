package edu.campus.circulation;

import edu.campus.circulation.repository.DataAccessException;
import edu.campus.circulation.repository.DemoDatabase;
import edu.campus.circulation.service.DemoService;
import edu.campus.circulation.ui.DemoWindow;
import edu.campus.circulation.ui.DesktopLogin;
import java.awt.GraphicsEnvironment;
import java.io.IOException;
import java.nio.file.Path;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;

public final class App {
    private static final Logger LOGGER = Logger.getLogger(App.class.getName());

    private App() {}

    public static void main(String[] args) {
        if (java.util.Arrays.asList(args).contains("--server")) {
            edu.campus.circulation.web.ServerApp.main(args);
            return;
        }
        if (GraphicsEnvironment.isHeadless()) {
            LOGGER.severe("需要图形桌面环境，请在桌面会话中启动应用。");
            System.exit(1);
            return;
        }
        if (java.util.Arrays.asList(args).contains("--desktop-server")) {
            SwingUtilities.invokeLater(DesktopLogin::open);
            return;
        }
        Path file = Path.of(System.getProperty("campus.demo.db", "data/demo.db")).toAbsolutePath();
        try {
            DemoService service = new DemoService(DemoDatabase.open(file));
            var profiles = service.profiles();
            SwingUtilities.invokeLater(() -> DemoWindow.open(service, file, profiles));
        } catch (IOException | DataAccessException failure) {
            LOGGER.log(Level.SEVERE, "演示数据库初始化失败", failure);
            SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(null,
                    "无法打开演示数据库。请检查文件权限和数据库版本。\n" + file,
                    "启动失败", JOptionPane.ERROR_MESSAGE));
        }
    }
}
