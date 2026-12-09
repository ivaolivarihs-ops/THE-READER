package com.thereader.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.UriPermission;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@CapacitorPlugin(name = "ReaderNative")
public class ReaderNativePlugin extends Plugin {

    private static WeakReference<ReaderNativePlugin> activeInstance = new WeakReference<>(null);

    private final ExecutorService pdfExecutor = Executors.newSingleThreadExecutor();
    private final AtomicLong activeGeneration = new AtomicLong(0);
    private ParcelFileDescriptor activePfd = null;
    private PdfRenderer activeRenderer = null;

    @Override
    public void load() {
        super.load();
        activeInstance = new WeakReference<>(this);
    }

    public static void onSystemTrimMemory(int level) {
        ReaderNativePlugin inst = activeInstance.get();
        if (inst != null) {
            JSObject data = new JSObject();
            data.put("level", level);
            inst.notifyListeners("memoryPressure", data);
            inst.pdfExecutor.execute(inst::prunePageCacheDir);
        }
    }

    @PluginMethod
    public void pickDocument(PluginCall call) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/pdf", "application/epub+zip"});
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(call, intent, "handlePickDocumentResult");
    }

    @ActivityCallback
    private void handlePickDocumentResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) {
            call.reject("CANCELLED");
            return;
        }
        Uri uri = result.getData().getData();
        if (uri == null) {
            call.reject("NO_URI");
            return;
        }

        ContentResolver resolver = getContext().getContentResolver();
        boolean persisted = false;
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            List<UriPermission> perms = resolver.getPersistedUriPermissions();
            for (UriPermission p : perms) {
                if (p.getUri().equals(uri) && p.isReadPermission()) {
                    persisted = true;
                    break;
                }
            }
        } catch (SecurityException ignored) {
            persisted = false;
        }

        String name = "Document";
        long size = -1;
        try (Cursor cursor = resolver.query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0) name = cursor.getString(nameIdx);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx);
            }
        } catch (Exception ignored) {}

        // Only if the storage provider refused persistable URI permissions,
        // store a local fallback copy in filesDir so access is never lost after reboot.
        String finalUri = uri.toString();
        boolean usedFallbackCopy = false;
        if (!persisted && size > 0 && size <= 300L * 1024L * 1024L) {
            File fallback = copyToPersistentFallback(uri, name);
            if (fallback != null) {
                finalUri = Uri.fromFile(fallback).toString();
                usedFallbackCopy = true;
                persisted = true;
            }
        }

        String mimeType = resolver.getType(uri);
        JSObject ret = new JSObject();
        ret.put("uri", finalUri);
        ret.put("name", name);
        ret.put("size", size);
        ret.put("mimeType", mimeType != null ? mimeType : "");
        ret.put("persisted", persisted);
        ret.put("usedFallbackCopy", usedFallbackCopy);
        call.resolve(ret);
    }

    private File copyToPersistentFallback(Uri uri, String displayName) {
        File dir = new File(getContext().getFilesDir(), "linked_fallback");
        if (!dir.exists() && !dir.mkdirs()) return null;
        String safeName = System.currentTimeMillis() + "_" + displayName.replaceAll("[^a-zA-Z0-9._-]", "_");
        File dest = new File(dir, safeName);
        try (InputStream is = getContext().getContentResolver().openInputStream(uri);
             FileOutputStream fos = new FileOutputStream(dest)) {
            if (is == null) return null;
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) {
                fos.write(buf, 0, n);
            }
            return dest;
        } catch (Exception e) {
            if (dest.exists()) dest.delete();
            return null;
        }
    }

    private ParcelFileDescriptor openDescriptorWithRetry(Uri uri) throws FileNotFoundException {
        ContentResolver resolver = getContext().getContentResolver();
        try {
            return resolver.openFileDescriptor(uri, "r");
        } catch (FileNotFoundException | SecurityException firstErr) {
            // Brief retry in case external storage/document provider is still waking up after boot
            try { Thread.sleep(250); } catch (InterruptedException ignored) {}
            return resolver.openFileDescriptor(uri, "r");
        }
    }

    @PluginMethod
    public void renderPdfCover(PluginCall call) {
        String uriStr = call.getString("uri");
        if (uriStr == null || uriStr.isEmpty()) {
            call.reject("MISSING_URI");
            return;
        }
        pdfExecutor.execute(() -> {
            ParcelFileDescriptor pfd = null;
            PdfRenderer renderer = null;
            try {
                pfd = openDescriptorWithRetry(Uri.parse(uriStr));
                if (pfd == null) {
                    call.reject("FILE_NOT_FOUND");
                    return;
                }
                renderer = new PdfRenderer(pfd);
                int pageCount = renderer.getPageCount();
                if (pageCount <= 0) {
                    call.reject("EMPTY_PDF");
                    return;
                }
                File outFile = new File(getPageCacheDir(), "cover_" + System.currentTimeMillis() + ".jpg");
                JSObject pageRes = renderSinglePageToFile(renderer, 0, 320, 78, outFile);
                JSObject ret = new JSObject();
                ret.put("filePath", pageRes.getString("filePath"));
                ret.put("pageCount", pageCount);
                call.resolve(ret);
            } catch (SecurityException se) {
                call.reject("PERMISSION_DENIED", se);
            } catch (FileNotFoundException fnfe) {
                call.reject("FILE_NOT_FOUND", fnfe);
            } catch (Exception e) {
                call.reject("CORRUPT_PDF", e);
            } finally {
                if (renderer != null) {
                    try { renderer.close(); } catch (Exception ignored) {}
                }
                if (pfd != null) {
                    try { pfd.close(); } catch (Exception ignored) {}
                }
            }
        });
    }

    @PluginMethod
    public void openPdf(PluginCall call) {
        String uriStr = call.getString("uri");
        if (uriStr == null || uriStr.isEmpty()) {
            call.reject("MISSING_URI");
            return;
        }
        final long gen = activeGeneration.incrementAndGet();
        pdfExecutor.execute(() -> {
            closeActivePdfInternal();
            prunePageCacheDir();
            if (gen != activeGeneration.get()) {
                call.reject("CANCELLED");
                return;
            }
            try {
                activePfd = openDescriptorWithRetry(Uri.parse(uriStr));
                if (activePfd == null) {
                    call.reject("FILE_NOT_FOUND");
                    return;
                }
                activeRenderer = new PdfRenderer(activePfd);
                int count = activeRenderer.getPageCount();
                int defaultW = 800;
                int defaultH = 1200;
                if (count > 0) {
                    PdfRenderer.Page first = activeRenderer.openPage(0);
                    defaultW = first.getWidth();
                    defaultH = first.getHeight();
                    first.close();
                }
                JSObject ret = new JSObject();
                ret.put("pageCount", count);
                ret.put("defaultWidth", defaultW);
                ret.put("defaultHeight", defaultH);
                ret.put("generation", gen);
                call.resolve(ret);
            } catch (SecurityException se) {
                closeActivePdfInternal();
                call.reject("PERMISSION_DENIED", se);
            } catch (FileNotFoundException fnfe) {
                closeActivePdfInternal();
                call.reject("FILE_NOT_FOUND", fnfe);
            } catch (Exception e) {
                closeActivePdfInternal();
                call.reject("CORRUPT_PDF", e);
            }
        });
    }

    @PluginMethod
    public void cancelPendingRenders(PluginCall call) {
        long gen = activeGeneration.incrementAndGet();
        JSObject ret = new JSObject();
        ret.put("generation", gen);
        call.resolve(ret);
    }

    @PluginMethod
    public void renderPdfPage(PluginCall call) {
        Integer pageIndex = call.getInt("pageIndex", 0);
        Integer targetWidth = call.getInt("targetWidth", 800);
        Long reqGen = call.getLong("generation");
        if (pageIndex == null) pageIndex = 0;
        if (targetWidth == null) targetWidth = 800;
        final int idx = pageIndex;
        // Cap width to 960px for 4 GB RAM safety while preserving crisp manhwa text
        final int reqWidth = Math.max(320, Math.min(960, targetWidth));

        pdfExecutor.execute(() -> {
            if (reqGen != null && reqGen != activeGeneration.get()) {
                call.reject("CANCELLED");
                return;
            }
            if (activeRenderer == null) {
                call.reject("PDF_NOT_OPEN");
                return;
            }
            if (idx < 0 || idx >= activeRenderer.getPageCount()) {
                call.reject("INVALID_PAGE");
                return;
            }
            try {
                long g = reqGen != null ? reqGen : activeGeneration.get();
                File outFile = new File(getPageCacheDir(), "p_" + g + "_" + idx + "_" + reqWidth + ".jpg");
                JSObject res = renderSinglePageToFile(activeRenderer, idx, reqWidth, 84, outFile);
                res.put("pageIndex", idx);
                call.resolve(res);
            } catch (OutOfMemoryError oom) {
                System.gc();
                prunePageCacheDir();
                call.reject("OUT_OF_MEMORY");
            } catch (Exception e) {
                call.reject("RENDER_FAILED", e);
            }
        });
    }

    @PluginMethod
    public void closePdf(PluginCall call) {
        activeGeneration.incrementAndGet();
        pdfExecutor.execute(() -> {
            closeActivePdfInternal();
            prunePageCacheDir();
            call.resolve();
        });
    }

    @PluginMethod
    public void readEpubEntry(PluginCall call) {
        String uriStr = call.getString("uri");
        String entryPath = call.getString("entryPath");
        Boolean asBase64 = call.getBoolean("asBase64", false);
        if (uriStr == null || entryPath == null) {
            call.reject("MISSING_ARGS");
            return;
        }
        pdfExecutor.execute(() -> {
            try (InputStream is = getContext().getContentResolver().openInputStream(Uri.parse(uriStr));
                 ZipInputStream zis = new ZipInputStream(is)) {
                ZipEntry entry;
                while ((entry = zis.getNextEntry()) != null) {
                    if (entry.getName().equals(entryPath)) {
                        if (Boolean.TRUE.equals(asBase64)) {
                            // Stream image directly to cache file instead of large base64 bridge strings
                            File outFile = new File(getPageCacheDir(), "epub_" + Math.abs(entryPath.hashCode()) + ".img");
                            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                                byte[] buf = new byte[16384];
                                int n;
                                while ((n = zis.read(buf)) > 0) {
                                    fos.write(buf, 0, n);
                                }
                            }
                            JSObject ret = new JSObject();
                            ret.put("filePath", outFile.getAbsolutePath());
                            call.resolve(ret);
                            return;
                        } else {
                            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                            byte[] buf = new byte[16384];
                            int n;
                            while ((n = zis.read(buf)) > 0) {
                                baos.write(buf, 0, n);
                            }
                            JSObject ret = new JSObject();
                            ret.put("text", baos.toString("UTF-8"));
                            call.resolve(ret);
                            return;
                        }
                    }
                    zis.closeEntry();
                }
                call.reject("ENTRY_NOT_FOUND");
            } catch (SecurityException se) {
                call.reject("PERMISSION_DENIED", se);
            } catch (FileNotFoundException fnfe) {
                call.reject("FILE_NOT_FOUND", fnfe);
            } catch (IOException ioe) {
                call.reject("CORRUPT_EPUB", ioe);
            }
        });
    }

    private File getPageCacheDir() {
        File dir = new File(getContext().getCacheDir(), "reader_pages");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void prunePageCacheDir() {
        File dir = new File(getContext().getCacheDir(), "reader_pages");
        if (!dir.exists()) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.getName().startsWith("cover_")) {
                f.delete();
            }
        }
    }

    private JSObject renderSinglePageToFile(PdfRenderer renderer, int pageIndex, int reqWidth, int quality, File outFile) throws IOException {
        PdfRenderer.Page page = renderer.openPage(pageIndex);
        Bitmap bitmap = null;
        try {
            int origW = Math.max(1, page.getWidth());
            int origH = Math.max(1, page.getHeight());
            float scale = reqWidth / (float) origW;
            int w = Math.max(1, Math.round(origW * scale));
            int h = Math.max(1, Math.round(origH * scale));
            // Strict 1800px height cap per bitmap (~6.9 MB max ARGB_8888) for 4 GB RAM devices
            if (h > 1800) {
                float clampScale = 1800f / h;
                w = Math.max(1, Math.round(w * clampScale));
                h = 1800;
            }
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.WHITE);
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            try (FileOutputStream fos = new FileOutputStream(outFile)) {
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, fos);
            }
            JSObject res = new JSObject();
            res.put("filePath", outFile.getAbsolutePath());
            res.put("width", origW);
            res.put("height", origH);
            return res;
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
            page.close();
        }
    }

    private void closeActivePdfInternal() {
        if (activeRenderer != null) {
            try { activeRenderer.close(); } catch (Exception ignored) {}
            activeRenderer = null;
        }
        if (activePfd != null) {
            try { activePfd.close(); } catch (Exception ignored) {}
            activePfd = null;
        }
    }

    @Override
    protected void handleOnDestroy() {
        activeGeneration.incrementAndGet();
        closeActivePdfInternal();
        prunePageCacheDir();
        pdfExecutor.shutdownNow();
        super.handleOnDestroy();
    }
}
