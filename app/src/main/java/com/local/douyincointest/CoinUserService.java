package com.local.douyincointest;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.RemoteException;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

public final class CoinUserService extends Binder {
    public static final int TRANSACTION_EXEC = IBinder.FIRST_CALL_TRANSACTION;
    public static final int TRANSACTION_SCREENSHOT = IBinder.FIRST_CALL_TRANSACTION + 1;
    private static final int TRANSACTION_DESTROY = 16777115;

    public CoinUserService() {}

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == TRANSACTION_EXEC) {
            String command = data.readString();
            CommandResult result = runCommand(command == null ? "" : command);
            reply.writeNoException();
            reply.writeInt(result.code);
            reply.writeString(result.output);
            return true;
        }
        if (code == TRANSACTION_SCREENSHOT) {
            final ParcelFileDescriptor[] pipe;
            try { pipe = ParcelFileDescriptor.createPipe(); }
            catch (Throwable e) {
                reply.writeNoException(); reply.writeInt(0); reply.writeString(e.toString()); return true;
            }
            final ParcelFileDescriptor readSide = pipe[0];
            final ParcelFileDescriptor writeSide = pipe[1];
            reply.writeNoException();
            reply.writeInt(1);
            readSide.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            Thread writer = new Thread(() -> streamScreenshot(writeSide), "dy-screencap");
            writer.setDaemon(true);
            try { writer.start(); } catch (Throwable ignored) {
                try { writeSide.close(); } catch (Throwable ignoredClose) {}
            }
            return true;
        }
        if (code == TRANSACTION_DESTROY) { System.exit(0); return true; }
        return super.onTransact(code, data, reply, flags);
    }

    private static void streamScreenshot(ParcelFileDescriptor writeSide) {
        Process process = null;
        try (ParcelFileDescriptor.AutoCloseOutputStream out =
                     new ParcelFileDescriptor.AutoCloseOutputStream(writeSide)) {
            process = new ProcessBuilder("/system/bin/screencap", "-p").start();
            try (InputStream in = process.getInputStream()) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) >= 0) if (n > 0) out.write(buffer, 0, n);
                out.flush();
            }
            process.waitFor();
        } catch (Throwable ignored) {
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static CommandResult runCommand(String command) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", command);
            pb.redirectErrorStream(true);
            process = pb.start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) out.append(line).append('\n');
            }
            int exitCode = process.waitFor();
            return new CommandResult(exitCode, out.toString().trim());
        } catch (Throwable e) {
            return new CommandResult(-1, e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            if (process != null) process.destroy();
        }
    }

    private static final class CommandResult {
        final int code; final String output;
        CommandResult(int code, String output) { this.code = code; this.output = output == null ? "" : output; }
    }
}
