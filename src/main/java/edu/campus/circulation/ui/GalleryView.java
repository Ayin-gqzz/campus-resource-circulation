package edu.campus.circulation.ui;

import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Image;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.filechooser.FileNameExtensionFilter;

final class GalleryView {
    private static final String JPEG = "data:image/jpeg;base64,";
    private GalleryView() {}

    static List<File> choose(Component parent, File directory) {
        var picker = new JFileChooser(directory);
        picker.setDialogTitle("选择物品图片");
        picker.setMultiSelectionEnabled(true);
        picker.setAcceptAllFileFilterUsed(false);
        picker.setFileFilter(new FileNameExtensionFilter("图片（JPG、PNG）", "jpg", "jpeg", "png"));
        if (picker.showOpenDialog(parent) != JFileChooser.APPROVE_OPTION) return null;
        var files = List.of(picker.getSelectedFiles());
        if (files.size() > 6) throw new IllegalArgumentException("最多可选 6 张图片。");
        return files;
    }

    static List<String> encode(List<File> files) {
        var photos = new ArrayList<String>();
        for (File file : files) {
            try {
                var image = ImageIO.read(file);
                if (image == null) throw new IOException();
                double ratio = Math.min(1, 800.0 / Math.max(image.getWidth(), image.getHeight()));
                var result = new BufferedImage(Math.max(1, (int) (image.getWidth() * ratio)),
                        Math.max(1, (int) (image.getHeight() * ratio)), BufferedImage.TYPE_INT_RGB);
                Graphics2D graphics = result.createGraphics();
                try {
                    graphics.setColor(Color.WHITE);
                    graphics.fillRect(0, 0, result.getWidth(), result.getHeight());
                    graphics.drawImage(image, 0, 0, result.getWidth(), result.getHeight(), null);
                } finally {
                    graphics.dispose();
                }
                var bytes = new ByteArrayOutputStream();
                ImageIO.write(result, "jpg", bytes);
                String photo = JPEG + Base64.getEncoder().encodeToString(bytes.toByteArray());
                if (photo.length() > 320000) throw new IllegalArgumentException("图片过大，请裁剪后重试：" + file.getName());
                photos.add(photo);
            } catch (IOException invalid) {
                throw new IllegalArgumentException("无法读取图片：" + file.getName(), invalid);
            }
        }
        return List.copyOf(photos);
    }

    static List<BufferedImage> decode(List<String> photos) {
        var result = new ArrayList<BufferedImage>();
        for (String photo : photos) {
            try {
                if (!photo.startsWith(JPEG)) continue;
                var bytes = Base64.getDecoder().decode(photo.substring(JPEG.length()));
                var image = ImageIO.read(new ByteArrayInputStream(bytes));
                if (image != null) result.add(image);
            } catch (IOException | IllegalArgumentException ignored) {
                // Continue with the other pictures when an older gallery contains invalid data.
            }
        }
        return result;
    }

    static ImageIcon previewIcon(BufferedImage image, int width, int height) {
        double ratio = Math.min((double) width / image.getWidth(), (double) height / image.getHeight());
        return new ImageIcon(image.getScaledInstance(Math.max(1, (int) (image.getWidth() * ratio)),
                Math.max(1, (int) (image.getHeight() * ratio)), Image.SCALE_SMOOTH));
    }

    static int showEnlarged(JFrame owner, String title, List<BufferedImage> photos, int start) {
        int[] page = {start};
        var dialog = new JDialog(owner, title, true);
        var picture = new JButton();
        var arrows = new JPanel();
        var previous = new JButton("上一张");
        var next = new JButton("下一张");
        var close = new JButton("关闭");
        var count = new JLabel();
        Dimension screen = owner.getGraphicsConfiguration().getBounds().getSize();
        int width = screen.width - 100;
        int height = screen.height - 180;
        picture.setPreferredSize(new Dimension(width, height));
        Runnable render = () -> {
            picture.setIcon(previewIcon(photos.get(page[0]), width - 32, height - 32));
            count.setText((page[0] + 1) + " / " + photos.size());
            previous.setEnabled(page[0] > 0);
            next.setEnabled(page[0] < photos.size() - 1);
        };
        previous.addActionListener(e -> { page[0]--; render.run(); });
        next.addActionListener(e -> { page[0]++; render.run(); });
        close.addActionListener(e -> dialog.dispose());
        bind(dialog, KeyEvent.VK_LEFT, previous);
        bind(dialog, KeyEvent.VK_RIGHT, next);
        bind(dialog, KeyEvent.VK_ESCAPE, close);
        arrows.add(previous);
        arrows.add(count);
        arrows.add(next);
        arrows.add(close);
        dialog.add(picture, BorderLayout.CENTER);
        dialog.add(arrows, BorderLayout.SOUTH);
        render.run();
        dialog.pack();
        dialog.setLocationRelativeTo(owner);
        dialog.setVisible(true);
        dialog.dispose();
        return page[0];
    }

    private static void bind(JDialog dialog, int key, JButton button) {
        var root = dialog.getRootPane();
        String name = "key-" + key;
        root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key, 0), name);
        root.getActionMap().put(name, new AbstractAction() {
            @Override public void actionPerformed(java.awt.event.ActionEvent event) { button.doClick(); }
        });
    }
}
