package com.vanta7x.webplayer;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.util.Log;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * A log that survives the things that keep eating our evidence: the logcat ring buffer
 * wrapping, and the USB connection dropping halfway through a capture.
 *
 * <p>Two sources go into one file:
 *
 * <ul>
 *   <li>Everything this app logs itself (lifecycle, media-session events, keep-active state),
 *       written directly so it is in the file even if the logcat tail never starts.
 *   <li>A tail of the app's own logcat. An app without {@code READ_LOGS} can still read the
 *       lines written by its own UID, and that includes Gecko's console output
 *       ({@code consoleOutput(true)} -> tag {@code GeckoConsole}) and the Gecko child
 *       processes, which share this app's UID. That is where page-level playback errors show
 *       up. System processes such as the media server are not readable this way.
 * </ul>
 *
 * <p>The file lives in the app's external files directory and is shared through a FileProvider,
 * so no computer and no adb are needed to hand it over.
 */
final class LogStore {

    private static final String TAG = "WebPlayer";
    private static final String FILE_NAME = "webplayer.log";
    private static final long MAX_BYTES = 4 * 1024 * 1024;

    private static final Object LOCK = new Object();

    private static File sFile;
    private static long sBytes;
    private static boolean sLogcatStarted;

    private LogStore() {
    }

    /** Idempotent; safe to call from the Activity and the service. */
    static void init(Context context) {
        synchronized (LOCK) {
            if (sFile != null) {
                return;
            }
            File dir = context.getExternalFilesDir(null);
            if (dir == null) {
                dir = context.getFilesDir();
            }
            sFile = new File(dir, FILE_NAME);
            sBytes = sFile.exists() ? sFile.length() : 0;
            startLogcatTailLocked();
        }
        log("LOG", "session start, log file " + file(context).getAbsolutePath());
    }

    /** Writes one line to the file and to logcat, so either channel is enough on its own. */
    static void log(String event, String message) {
        Log.i(TAG, event + ": " + message);

        String line = stamp() + " " + event + ": " + message;
        synchronized (LOCK) {
            writeLocked(line);
        }
    }

    static File file(Context context) {
        synchronized (LOCK) {
            if (sFile != null) {
                return sFile;
            }
        }
        init(context);
        synchronized (LOCK) {
            return sFile;
        }
    }

    /**
     * Hands the log to whatever the user wants to send it through (Telegram, Drive, email...).
     * Returns false if there is nothing to share yet.
     */
    static boolean share(Context context) {
        File log = file(context);
        if (!log.exists() || log.length() == 0) {
            Toast.makeText(context, "No log yet - use the app first", Toast.LENGTH_SHORT).show();
            return false;
        }

        try {
            Uri uri = FileProvider.getUriForFile(
                    context, context.getPackageName() + ".fileprovider", log);
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .putExtra(Intent.EXTRA_SUBJECT, "Web Player log")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            // ClipData as well as the flag: without it some targets never get read permission
            // once the chooser has handed the intent over. setClipData returns void.
            send.setClipData(android.content.ClipData.newRawUri("log", uri));
            context.startActivity(Intent.createChooser(send, "Share Web Player log"));
            log("LOG", "shared log (" + log.length() + " bytes)");
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not share log", e);
            log("LOG", "share failed: " + e);
            return false;
        }
    }

    private static String stamp() {
        return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
    }

    /** Caller holds {@link #LOCK}. */
    private static void writeLocked(String line) {
        if (sFile == null) {
            return;
        }

        try {
            if (sBytes > MAX_BYTES) {
                File parent = sFile.getParentFile();
                File rotated = new File(parent, FILE_NAME + ".1");
                if (rotated.exists()) {
                    rotated.delete();
                }
                if (!sFile.renameTo(rotated)) {
                    // Could not rotate: keep writing rather than lose the log.
                    sBytes = 0;
                } else {
                    sFile = new File(parent, FILE_NAME);
                    sBytes = 0;
                }
            }

            // Open/append/close per line: the file is complete even if the process dies
            // mid-write, which is exactly when we need it.
            FileOutputStream out = new FileOutputStream(sFile, true);
            try {
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            } finally {
                out.close();
            }
            sBytes += line.length() + 1;
        } catch (Exception e) {
            Log.w(TAG, "Could not write log file", e);
        }
    }

    /**
     * Runs {@code logcat} as this app's own UID and appends everything it prints. No permission
     * is needed because logd only returns the caller's own lines without {@code READ_LOGS}.
     * The stream starts with the buffer contents, so the previous run is in the file too.
     */
    private static void startLogcatTailLocked() {
        if (sLogcatStarted) {
            return;
        }
        sLogcatStarted = true;

        Thread tail = new Thread(() -> {
            try {
                Process process = new ProcessBuilder("/system/bin/logcat", "-v", "threadtime")
                        .redirectErrorStream(true)
                        .start();
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    synchronized (LOCK) {
                        writeLocked(line);
                    }
                }
                synchronized (LOCK) {
                    writeLocked(stamp() + " LOG: logcat tail ended");
                }
            } catch (Exception e) {
                Log.w(TAG, "logcat tail could not run", e);
            }
        }, "logcat-tail");
        tail.setDaemon(true);
        tail.start();
    }
}
