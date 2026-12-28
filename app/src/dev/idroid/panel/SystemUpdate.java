// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updating a device's system to the version Device names, with its apps and data: the new
 * firmware is downloaded while the installed system goes on running, then that system is
 * powered off, its Data volume (root/private/var) is set aside and the rest of its root
 * deleted, the new root is installed as a first install is, and the Data volume goes into it.
 * The data's migration record names the old build, so the new system migrates the data at its
 * first boot, as after an update on a phone (fwprep's markMigrated writes the record only for
 * a new Data volume).
 *
 * files/update marks an update under way, from its start until its Data volume is in the new
 * root; files/update-data holds that volume between the old root and the new. An update that
 * stops part way goes on where it stopped when it is started again: the download resumes,
 * and an install that failed starts over with the volume still set aside.
 */
final class SystemUpdate {
    private static final String TAG = "iDroid";
    private static final Pattern KEY = Pattern.compile("<key>(ProductVersion|ProductBuildVersion)</key>\\s*<string>([^<]*)</string>");

    private SystemUpdate() {}

    private static File marker(Context c) {
        return new File(Kernel.home(c), "update");
    }

    private static File keptData(Context c) {
        return new File(Kernel.home(c), "update-data");
    }

    /** The installed system's version and build, from its SystemVersion.plist, or null. */
    static String[] installed(Context c, Device d) {
        return installedAt(new File(d.home(c), "root"));
    }

    /** The version and build of the system in root, from its SystemVersion.plist, or null. */
    static String[] installedAt(File root) {
        File plist = new File(root, "System/Library/CoreServices/SystemVersion.plist");
        if (!plist.isFile()) return null;
        try {
            String text = new String(Files.readAllBytes(plist.toPath()), StandardCharsets.UTF_8);
            String version = null, build = null;
            for (Matcher m = KEY.matcher(text); m.find(); ) {
                if (m.group(1).equals("ProductVersion")) version = m.group(2);
                else build = m.group(2);
            }
            return version != null && build != null ? new String[] {version, build} : null;
        } catch (IOException e) {
            Log.w(TAG, "cannot read " + plist, e);
            return null;
        }
    }

    /** Whether the installed system of the current device is older than the one Device names. */
    static boolean available(Context c) {
        Device d = Device.current(c);
        String[] v = installed(c, d);
        return v != null && compare(v[0], d.version) < 0;
    }

    /** Whether an update was started and has not finished. */
    static boolean pending(Context c) {
        return marker(c).exists() || keptData(c).exists();
    }

    /** "27.2.1" before "27.3": by their numbers, part by part. */
    static int compare(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? parse(x[i]) : 0, q = i < y.length ? parse(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static int parse(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Starts the update: what an earlier firmware's download left is deleted (a member of the
     * same name and size, the device tree, would pass for the new one's), then the download
     * begins. DownloadService then calls setAside and the install.
     */
    static void start(Context c) throws IOException {
        if (!marker(c).exists() && !marker(c).createNewFile()) throw new IOException("cannot write " + marker(c));
        if (!keptData(c).exists()) {
            File[] old = FirmwareDownload.dir(c).listFiles();
            if (old != null) for (File f : old) FirmwareInstall.deleteTree(f);
        }
        DownloadService.start(c);
    }

    /**
     * Once the new firmware is downloaded: powers the installed system off, sets its Data
     * volume aside and deletes the rest of its root, which frees the storage the install
     * needs. Returns whether the root is gone.
     */
    static boolean setAside(Context c) {
        synchronized (Kernel.class) {
            Device d = Device.current(c);
            Kernel.switchTo(c, d);  // powers it off
            File root = new File(d.home(c), "root"), data = new File(root, "private/var"), kept = keptData(c);
            if (!kept.exists() && data.isDirectory() && !data.renameTo(kept)) {
                Log.e(TAG, "system update: cannot set " + data + " aside");
                return false;
            }
            File trash = Kernel.trash(c);
            trash.mkdirs();
            if (root.exists() && !root.renameTo(new File(trash, d.model + "-root-" + System.nanoTime()))) {
                Log.e(TAG, "system update: cannot move " + root + " aside");
                return false;
            }
        }
        Kernel.finishDeleting(c);
        return true;
    }

    /**
     * After the install put the new root in place: the Data volume set aside replaces the one
     * the install made. Where it cannot, the new root keeps its own and the set-aside volume
     * stays for the next attempt.
     */
    static void restoreData(Context c, File root) throws IOException {
        File kept = keptData(c);
        if (kept.isDirectory()) {
            File fresh = new File(root, "private/var"), aside = new File(root, "private/var.new");
            if (fresh.exists() && !fresh.renameTo(aside)) throw new IOException("cannot move " + fresh);
            if (!kept.renameTo(fresh)) {
                aside.renameTo(fresh);
                throw new IOException("cannot move " + kept + " into the new system");
            }
            FirmwareInstall.deleteTree(aside);
            Log.i(TAG, "system update: the data is in the new system");
        }
        marker(c).delete();
    }
}
