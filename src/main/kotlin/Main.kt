package org.example

import org.example.desktop.AppFiles
import org.example.desktop.DesktopWindow
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import javax.swing.JOptionPane
import javax.swing.SwingUtilities

fun main() {
    SwingUtilities.invokeLater {
        try {
            val files = AppFiles(AppFiles.defaultDirectory())
            Files.createDirectories(files.directory)
            val channel = FileChannel.open(files.directory.resolve("app.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE)
            val lock = channel.tryLock()
            if (lock == null) {
                channel.close()
                JOptionPane.showMessageDialog(null, "Панель типографии уже открыта.")
                return@invokeLater
            }
            Runtime.getRuntime().addShutdownHook(Thread {
                lock.release()
                channel.close()
            })
            DesktopWindow(files).show()
        } catch (_: Exception) {
            JOptionPane.showMessageDialog(null,
                "Не удалось открыть панель. Проверьте файлы в папке ${AppFiles.defaultDirectory()}.",
                "Панель типографии", JOptionPane.ERROR_MESSAGE)
        }
    }
}
