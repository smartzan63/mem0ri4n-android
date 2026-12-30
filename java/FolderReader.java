package org.localmemory.shell;

import android.content.ContentResolver;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import java.io.*;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One read-only SAF operation per private connection. Raw bytes follow a size header. */
final class FolderReader implements Closeable {
    private static final long LIMIT = 8L * 1024 * 1024;
    private static final String[] COLUMNS = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE
    };

    private final Context app;
    private final ContentResolver resolver;
    private final File path;
    private final LocalSocket listener = new LocalSocket();
    private final LocalServerSocket server;
    private volatile boolean closed;
    private volatile LocalSocket active;

    FolderReader(Context context) throws IOException {
        app = context.getApplicationContext();
        resolver = app.getContentResolver();
        path = new File(app.getFilesDir(), "folder.sock");
        if (path.exists() && !path.delete()) throw new IOException("Stale folder socket");
        try {
            listener.bind(new LocalSocketAddress(path.getAbsolutePath(),
                    LocalSocketAddress.Namespace.FILESYSTEM));
            server = new LocalServerSocket(listener.getFileDescriptor());
        } catch (IOException e) {
            listener.close();
            throw e;
        }
        Thread thread = new Thread(this::serve, "folder-reader");
        thread.setDaemon(true);
        thread.start();
    }

    private void serve() {
        while (!closed) {
            LocalSocket client;
            try { client = server.accept(); }
            catch (IOException stopped) { return; }
            try (LocalSocket c = client) {
                active = c;
                if (closed || c.getPeerCredentials().getUid() != android.os.Process.myUid()) continue;
                c.setSoTimeout(15000);
                Reply reply = new Reply(c.getOutputStream());
                try {
                    handle(request(c.getInputStream()), reply);
                } catch (Exception e) {
                    // Once a size is sent, EOF signals a short read. Never append JSON to a pack.
                    if (!reply.sent) {
                        String reason = e instanceof RequestError ? e.getMessage()
                            : e instanceof SecurityException ? "Folder access lost. Choose the folder again."
                            : e instanceof FileNotFoundException ? "Entry not found"
                            : e instanceof JSONException ? "Invalid request"
                            : "Folder access failed (" + e.getClass().getSimpleName() + ")";
                        reply.header(new JSONObject().put("error", reason));
                    }
                }
            } catch (IOException | JSONException ignored) {
                // A disconnected or timed-out client cannot receive an error.
            } finally { active = null; }
        }
    }

    private static final class RequestError extends IOException {
        RequestError(String reason) { super(reason); }
    }

    private static final class Reply {
        final OutputStream out;
        boolean sent;
        Reply(OutputStream out) { this.out = out; }
        void header(JSONObject value) throws IOException {
            byte[] line = (value.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            sent = true;
            out.write(line);
        }
    }

    private static JSONObject request(InputStream in) throws IOException, JSONException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        StringBuilder text = new StringBuilder();
        while (text.length() <= 16384) {
            int c = reader.read();
            if (c < 0) throw new RequestError("Incomplete request");
            if (c == '\n') return new JSONObject(text.toString());
            text.append((char)c);
        }
        throw new RequestError("Request too long");
    }

    private static boolean validName(String s) {
        return s != null && !s.isEmpty() && !s.equals(".") && !s.equals("..")
            && s.indexOf('/') < 0 && s.indexOf('\\') < 0 && s.indexOf('\0') < 0;
    }

    private void handle(JSONObject req, Reply reply) throws IOException, JSONException {
        String op = req.getString("op");
        if (!(req.get("path") instanceof String)) throw new RequestError("Expected relative path");
        String relative = req.getString("path");
        if (!op.equals("read") && !op.equals("list")) throw new RequestError("Unknown operation");
        if (!relative.isEmpty()) {
            for (String part : relative.split("/", -1))
                if (!validName(part)) throw new RequestError("Invalid path component");
        } else if (op.equals("read")) throw new RequestError("Expected a file");
        FolderList.Folder folder = IndexScopes.list(app).find(req.getString("scope"));
        if (folder == null) throw new RequestError("Unknown folder");
        String selected = folder.tree;
        if (selected == null) throw new RequestError("Choose a folder first");
        if (!HomeIndex.id(selected).equals(req.getString("tree")))
            throw new RequestError("Folder selection changed. Retry indexing.");
        Uri tree = Uri.parse(selected);
        if (!ContentResolver.SCHEME_CONTENT.equals(tree.getScheme()) || !DocumentsContract.isTreeUri(tree))
            throw new RequestError("Choose the folder again");
        String id = resolve(tree, relative);
        if (op.equals("list")) {
            JSONArray entries = new JSONArray();
            try (Cursor cursor = children(tree, id)) {
                while (cursor.moveToNext()) {
                    String name = cursor.getString(1);
                    if (!validName(name)) throw new RequestError("Invalid entry. Index unchanged.");
                    entries.put(new JSONArray().put(name).put(Document.MIME_TYPE_DIR.equals(cursor.getString(2))));
                }
            }
            reply.header(new JSONObject().put("entries", entries));
        } else {
            read(DocumentsContract.buildDocumentUriUsingTree(tree, id), reply);
        }
    }

    private Cursor children(Uri tree, String id) throws IOException {
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        Cursor result = resolver.query(uri, COLUMNS, null, null, null);
        if (result == null) throw new IOException("No directory cursor");
        if (result.getExtras().containsKey(DocumentsContract.EXTRA_ERROR)) {
            result.close();
            throw new RequestError("The provider could not list every file. Index unchanged.");
        }
        if (result.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING, false)) {
            result.close();
            throw new RequestError("Folder is still loading. Retry shortly.");
        }
        return result;
    }

    private String resolve(Uri tree, String path) throws IOException {
        String id = DocumentsContract.getTreeDocumentId(tree);
        if (path.isEmpty()) return id;
        // The system external storage provider uses volume:relative/path IDs.
        // Keep the original tree on every query so SAF enforces its grant.
        if ("com.android.externalstorage.documents".equals(tree.getAuthority()))
            return id + (id.endsWith(":") || id.endsWith("/") ? "" : "/") + path;
        for (String part : path.split("/")) {
            String found = null;
            try (Cursor cursor = children(tree, id)) {
                while (cursor.moveToNext()) {
                    if (!part.equals(cursor.getString(1))) continue;
                    if (found != null) throw new RequestError("Ambiguous document name");
                    found = cursor.getString(0);
                }
            }
            if (found == null) throw new FileNotFoundException();
            id = found;
        }
        return id;
    }

    boolean confirm(String selected, String nonce) {
        try {
            Uri tree=Uri.parse(selected);
            Uri doc=DocumentsContract.buildDocumentUriUsingTree(tree,resolve(tree,".mem0ri4n-refresh-"+nonce));
            try(InputStream in=resolver.openInputStream(doc)){
                for(byte b:nonce.getBytes(StandardCharsets.US_ASCII))if(in.read()!=b)return false;
                return in.read()==-1;
            }
        }catch(Exception e){return false;}
    }

    private void read(Uri uri, Reply reply) throws IOException, JSONException {
        try (AssetFileDescriptor asset = resolver.openAssetFileDescriptor(uri, "r")) {
            if (asset == null) throw new FileNotFoundException();
            long size = asset.getLength();
            if (size > LIMIT) throw new RequestError("File exceeds 8 MiB");
            try (InputStream input = asset.createInputStream()) {
                if (size >= 0) {
                    send(input, size, reply);
                    return;
                }
                // Pipe-backed providers can omit length. Count a bounded private copy
                // before announcing its size, keeping large documents off the Java heap.
                File tmp = File.createTempFile("folder", ".part", app.getCacheDir());
                try (RandomAccessFile cache = new RandomAccessFile(tmp, "rw")) {
                    if (!tmp.delete()) throw new IOException("Cannot unlink temporary file");
                    byte[] buf = new byte[65536];
                    size = 0;
                    for (int n; (n = input.read(buf)) != -1;) {
                        size += n;
                        if (size > LIMIT) throw new RequestError("File exceeds 8 MiB");
                        cache.write(buf, 0, n);
                    }
                    cache.seek(0);
                    reply.header(new JSONObject().put("size", size));
                    for (int n; (n = cache.read(buf)) != -1;) reply.out.write(buf, 0, n);
                }
            }
        }
    }

    private static void send(InputStream input, long size, Reply reply) throws IOException, JSONException {
        reply.header(new JSONObject().put("size", size));
        byte[] buf = new byte[(int)Math.min(65536, size)];
        for (long remaining = size; remaining > 0;) {
            int n = input.read(buf, 0, (int)Math.min(remaining, buf.length));
            if (n < 0) throw new EOFException();
            reply.out.write(buf, 0, n);
            remaining -= n;
        }
    }

    @Override public void close() throws IOException {
        closed = true;
        LocalSocket current = active;
        try {
            if (current != null) current.close();
        } finally {
            try { server.close(); }
            finally {
                try { listener.close(); }
                finally { path.delete(); }
            }
        }
    }
}
