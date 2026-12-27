package io.github.capsopasme.assistant.root;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.os.IBinder;

import java.lang.reflect.Method;

/**
 * Runs as root through app_process, like {@link IconTool}:
 *
 *   mute PKG UID CHANNEL       switch a notification channel off, as if the user had done it in
 *                              the system settings
 *
 * An app can't do this for its own foreground service: the system raises such a channel back to
 * "low" unless the user is the one who blocked it. Weather notifications need the notification
 * permission, and with it the keep-alive notification, which was invisible until then, would sit
 * in the shade for good.
 *
 * Prints "importance=N" (0 = off) as read back; "error=..." and a non-zero exit code otherwise.
 */
public final class NotifyTool {
    private NotifyTool() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            System.out.println("error=" + c.getClass().getSimpleName() + ": " + c.getMessage());
            code = 2;
        }
        System.out.flush();
        System.exit(code);
    }

    private static int run(String[] args) throws Exception {
        if (args.length < 4 || !args[0].equals("mute")) {
            System.out.println("error=usage: mute PKG UID CHANNEL");
            return 1;
        }
        String pkg = args[1];
        int uid = Integer.parseInt(args[2]);
        Object nm = service();
        // from the interface: the proxy class itself is not public
        Class<?> itf = Class.forName("android.app.INotificationManager");
        Method get = itf.getMethod("getNotificationChannelForPackage",
                String.class, int.class, String.class, String.class, boolean.class);
        Method update = itf.getMethod("updateNotificationChannelForPackage",
                String.class, int.class, NotificationChannel.class);
        NotificationChannel ch = (NotificationChannel) get.invoke(nm, pkg, uid, args[3], null, false);
        if (ch == null) {
            System.out.println("error=no such channel");
            return 3;
        }
        ch.setImportance(NotificationManager.IMPORTANCE_NONE);
        update.invoke(nm, pkg, uid, ch);
        ch = (NotificationChannel) get.invoke(nm, pkg, uid, args[3], null, false);
        System.out.println("importance=" + ch.getImportance());
        return ch.getImportance() == NotificationManager.IMPORTANCE_NONE ? 0 : 4;
    }

    private static Object service() throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "notification");
        if (b == null) throw new IllegalStateException("notification service not found");
        return Class.forName("android.app.INotificationManager$Stub").getMethod("asInterface", IBinder.class).invoke(null, b);
    }
}
