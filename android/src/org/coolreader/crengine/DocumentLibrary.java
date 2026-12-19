package org.coolreader.crengine;

import android.annotation.TargetApi;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** Access to user selected documents using the grants returned by Android's picker. */
@TargetApi(Build.VERSION_CODES.KITKAT)
public final class DocumentLibrary {
	static final String PATH_PREFIX = "@document:";
	private final Context context;
	private final ContentResolver resolver;
	private final SharedPreferences folders;

	public DocumentLibrary(Context context) {
		this.context = context.getApplicationContext();
		resolver = context.getContentResolver();
		folders = context.getSharedPreferences("book_folders", Context.MODE_PRIVATE);
	}

	@TargetApi(Build.VERSION_CODES.LOLLIPOP)
	public FileInfo addFolder(Uri tree) {
		Uri document = rootDocument(tree);
		resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION);
		String name = displayName(document);
		folders.edit().putString(tree.toString(), name).apply();
		return entry(document, name, true);
	}

	@TargetApi(Build.VERSION_CODES.LOLLIPOP)
	public List<FileInfo> getFolders() {
		List<FileInfo> result = new ArrayList<>();
		for (UriPermission grant : resolver.getPersistedUriPermissions()) {
			Uri tree = grant.getUri();
			String name = folders.getString(tree.toString(), null);
			if (grant.isReadPermission() && name != null)
				result.add(entry(rootDocument(tree), name, true));
		}
		Collections.sort(result, (a, b) -> a.filename.compareToIgnoreCase(b.filename));
		return result;
	}

	@TargetApi(Build.VERSION_CODES.LOLLIPOP)
	private static Uri rootDocument(Uri tree) {
		return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
	}

	public static Uri getUri(FileInfo item) {
		return Uri.parse(item.pathname.substring(PATH_PREFIX.length()));
	}

	@TargetApi(Build.VERSION_CODES.LOLLIPOP)
	public List<FileInfo> listFolder(FileInfo folder) throws IOException {
		Uri document = getUri(folder);
		Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(document, DocumentsContract.getDocumentId(document));
		String[] columns = { DocumentsContract.Document.COLUMN_DOCUMENT_ID,
				DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
				DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED };
		List<FileInfo> result = new ArrayList<>();
		try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
			if (cursor == null)
				throw new IOException("No document listing returned");
			while (cursor.moveToNext()) {
				String id = cursor.getString(0);
				String name = cursor.getString(1);
				if (id == null || name == null || name.isEmpty() || name.startsWith("."))
					continue;
				boolean directory = DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2));
				DocumentFormat format = directory ? null : DocumentFormat.byExtension(name);
				if (!directory && format == null && !name.toLowerCase(Locale.ROOT).endsWith(".zip"))
					continue;
				FileInfo item = entry(DocumentsContract.buildDocumentUriUsingTree(document, id), name, directory);
				item.format = format;
				item.size = cursor.getLong(3);
				item.createTime = cursor.getLong(4);
				if (!directory)
					item.documentReadingPath = readingFile(document.getAuthority() + ":" + id, name).getAbsolutePath();
				result.add(item);
			}
		}
		return result;
	}

	private static FileInfo entry(Uri uri, String name, boolean directory) {
		FileInfo item = new FileInfo();
		item.pathname = PATH_PREFIX + uri;
		item.filename = name;
		item.isDirectory = directory;
		return item;
	}

	public String displayName(Uri uri) {
		try (Cursor cursor = resolver.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
			if (cursor != null && cursor.moveToFirst()) {
				String name = cursor.getString(0);
				if (name != null && !name.isEmpty())
					return name;
			}
		} catch (IllegalArgumentException | UnsupportedOperationException ignored) {
			// Some providers expose a readable stream without document metadata.
		}
		String name = uri.getLastPathSegment();
		if (name == null || name.isEmpty())
			return "Book";
		return name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf(':')) + 1);
	}

	/** Give the native engine a stable private file, including for nonseekable providers. */
	public FileInfo copyForReading(Uri uri, String displayName) throws IOException {
		String name = displayName == null ? displayName(uri) : displayName;
		long modified = lastModified(uri);
		String identity = DocumentsContract.isDocumentUri(context, uri)
				? uri.getAuthority() + ":" + DocumentsContract.getDocumentId(uri) : uri.toString();
		File book = readingFile(identity, name);
		File directory = book.getParentFile();
		if (!directory.isDirectory() && !directory.mkdirs())
			throw new IOException("Could not create the book directory");
		File temp = File.createTempFile("book", ".tmp", directory);
		try {
			writeDocument(uri, temp);
			if (!temp.renameTo(book))
				throw new IOException("Could not save the book copy");
		} finally {
			temp.delete();
		}
		if (modified > 0)
			book.setLastModified(modified);
		FileInfo item = new FileInfo(book);
		item.filename = name;
		if (modified > 0)
			item.createTime = modified;
		return item;
	}

	private long lastModified(Uri uri) {
		try (Cursor cursor = resolver.query(uri,
				new String[] { DocumentsContract.Document.COLUMN_LAST_MODIFIED }, null, null, null)) {
			if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0))
				return cursor.getLong(0);
		} catch (IllegalArgumentException | UnsupportedOperationException | SecurityException ignored) {
			// Some providers expose the book stream without modification metadata.
		}
		return 0;
	}

	/** Use the same path for history lookup and for the reader's existing private copy. */
	private File readingFile(String identity, String name) throws IOException {
		String safeName = name.replace('/', '_').replace('\\', '_').replaceAll("\\p{Cntrl}", "_");
		if (safeName.isEmpty() || safeName.equals(".") || safeName.equals("..") || safeName.getBytes("UTF-8").length > 240) {
			int extension = safeName.lastIndexOf('.');
			String suffix = extension >= 0 ? safeName.substring(extension) : "";
			safeName = "book" + (suffix.matches("\\.[a-zA-Z0-9]{1,10}") ? suffix : "");
		}
		File directory = new File(new File(context.getFilesDir(), "opened_documents"), hash(identity));
		return new File(directory, safeName);
	}

	/** The cover extractor needs a seekable file. Do not keep a book copy just for its cover. */
	byte[] scanCover(FileInfo item) throws IOException {
		File temp = File.createTempFile("cover", ".tmp", context.getCacheDir());
		try {
			writeDocument(getUri(item), temp);
			return Services.getEngine().scanBookCover(temp.getAbsolutePath());
		} finally {
			temp.delete();
		}
	}

	private void writeDocument(Uri uri, File file) throws IOException {
		try (InputStream input = resolver.openInputStream(uri); FileOutputStream output = new FileOutputStream(file)) {
			if (input == null || Utils.copyStreamContent(output, input) == 0)
				throw new IOException("Document has no readable content");
		}
	}

	private static String hash(String value) throws IOException {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes("UTF-8"));
			return new BigInteger(1, digest).toString(16);
		} catch (NoSuchAlgorithmException e) {
			throw new IOException("SHA-256 is unavailable", e);
		}
	}
}
