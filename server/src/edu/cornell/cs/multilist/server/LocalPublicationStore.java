package edu.cornell.cs.multilist.server;

import edu.cornell.cs.multilist.server.SharingServer.RequestFailure;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import org.json.JSONObject;

/** The prototype store: the state in memory, optionally saved in an atomically replaced JSON file. */
final class LocalPublicationStore implements PublicationStore {
	private final Path file;
	private JSONObject state;

	/**
	 * Open the file, or start empty if file is null or absent. Throws IOException if the file was
	 * written by a server from before the global store.
	 */
	LocalPublicationStore(Path file) throws IOException {
		this.file = file == null ? null : file.toAbsolutePath();
		if (this.file == null || !Files.exists(this.file)) {
			if (this.file != null) Files.createDirectories(this.file.getParent());
			state = StoreFormat.empty();
			return;
		}
		JSONObject stored = new JSONObject(Files.readString(this.file));
		if (!StoreFormat.isCurrent(stored)) {
			throw new IOException(this.file + " was written by an earlier server, which stored each publication "
					+ "separately. Move it aside to start with an empty store.");
		}
		state = stored;
	}

	@Override
	public synchronized JSONObject transact(boolean write, Request request) throws IOException, SQLException, RequestFailure {
		LocalView view = new LocalView(write);
		JSONObject response = request.apply(view);
		if (view.next != null) {
			save(view.next);
			state = view.next;
		}
		return response;
	}

	/** The committed state and any replacement staged by this request. */
	private final class LocalView implements View {
		private final boolean write;
		private JSONObject next;

		LocalView(boolean write) {
			this.write = write;
		}

		@Override public boolean writes() { return write; }

		@Override public JSONObject load() { return next != null ? next : state; }

		@Override public void update(JSONObject previous, JSONObject entry) {
			if (!write) throw new IllegalStateException("A read-only transaction cannot write.");
			next = entry;
		}
	}

	/** Write state to the file, if there is one, replacing it atomically. */
	private void save(JSONObject state) throws IOException {
		if (file == null) return;
		Path temporary = Files.createTempFile(file.getParent(), "multilist-", ".tmp");
		try {
			try (FileChannel out = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
				ByteBuffer bytes = ByteBuffer.wrap(state.toString().getBytes(StandardCharsets.UTF_8));
				while (bytes.hasRemaining()) out.write(bytes);
				out.force(true);
			}
			Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(temporary);
		}
	}
}
