package com.thereader.app;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Base64;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

@CapacitorPlugin(name = "ReaderNative")
public class ReaderNativePlugin extends Plugin {

    private final ExecutorService pdfExecutor = Executors.newSingleThreadExecutor();
    private final AtomicLong activeGeneration = new AtomicLong(0);
    private ParcelFileDescriptor activePfd = null;
    private PdfRenderer activeRenderer = null;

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
        try {
            int takeFlags = result.getData().getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
            if (takeFlags == 0) takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
            getContext().getContentResolver().takePersistableUriPermission(uri, takeFlags);
        } catch (SecurityException ignored) {
            // Provider may not support persistable permissions; still readable in current session.
        }

        String name = "Document";
        long size = -1;
        ContentResolver resolver = getContext().getContentResolver();
        try (Cursor cursor = resolver.query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameIdx >= 0) name = cursor.getString(nameIdx);
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx);
            }
        } catch (Exception ignored) {}

        String mimeType = resolver.getType(uri);
        JSObject ret = new JSObject();
        ret.put("uri", uri.toString());
        ret.put("name", name);
        ret.put("size", size);
        ret.put("mimeType", mimeType != null ? mimeType : "");
        call.resolve(ret);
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
                Uri uri = Uri.parse(uriStr);
                pfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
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
                JSObject pageRes = renderSinglePageToResult(renderer, 0, 320, 78);
                JSObject ret = new JSObject();
                ret.put("dataUrl", pageRes.getString("dataUrl"));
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

    /**
     * Instant O(1) PDF open: only reads pageCount and page 0 aspect ratio.
     * Avoids iterating through hundreds of pages upfront on large 1GB-2GB PDFs.
     */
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
            if (gen != activeGeneration.get()) {
                call.reject("CANCELLED");
                return;
            }
            try {
                Uri uri = Uri.parse(uriStr);
                activePfd = getContext().getContentResolver().openFileDescriptor(uri, "r");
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
        Integer targetWidth = call.getInt("targetWidth", 860);
        Long reqGen = call.getLong("generation");
        if (pageIndex == null) pageIndex = 0;
        if (targetWidth == null) targetWidth = 860;
        final int idx = pageIndex;
        final int reqWidth = Math.max(320, Math.min(1200, targetWidth));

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
                JSObject res = renderSinglePageToResult(activeRenderer, idx, reqWidth, 85);
                res.put("pageIndex", idx);
                call.resolve(res);
            } catch (OutOfMemoryError oom) {
                System.gc();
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
                        ByteArrayOutputStream baos = new ByteArrayOutputStream();
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = zis.read(buf)) > 0) {
                            baos.write(buf, 0, n);
                        }
                        JSObject ret = new JSObject();
                        if (Boolean.TRUE.equals(asBase64)) {
                            ret.put("data", Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP));
                        } else {
                            ret.put("text", baos.toString("UTF-8"));
                        }
                        call.resolve(ret);
                        return;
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

    private JSObject renderSinglePageToResult(PdfRenderer renderer, int pageIndex, int reqWidth, int quality) {
        PdfRenderer.Page page = renderer.openPage(pageIndex);
        Bitmap bitmap = null;
        try {
            int origW = Math.max(1, page.getWidth());
            int origH = Math.max(1, page.getHeight());
            float scale = reqWidth / (float) origW;
            int w = Math.max(1, Math.round(origW * scale));
            int h = Math.max(1, Math.round(origH * scale));
            if (h > 2400) {
                float clampScale = 2400f / h;
                w = Math.max(1, Math.round(w * clampScale));
                h = 2400;
            }
            bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            bitmap.eraseColor(Color.WHITE);
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, baos);
            JSObject res = new JSObject();
            res.put("dataUrl", "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP));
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
        pdfExecutor.shutdownNow();
        super.handleOnDestroy();
    }
}
