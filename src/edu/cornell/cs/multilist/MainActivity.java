package edu.cornell.cs.multilist;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.ProgressDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.SuperscriptSpan;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.AtomicFile;
import android.view.*;
import android.view.ContextMenu.ContextMenuInfo;
import android.view.View.OnClickListener;
import android.view.View.OnKeyListener;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import android.widget.GridLayout.LayoutParams;
import android.widget.PopupMenu.OnMenuItemClickListener;
import edu.cornell.cs.multilist.model.Id;
import edu.cornell.cs.multilist.model.*;
import edu.cornell.cs.multilist.model.Item.Warning;
import edu.cornell.cs.multilist.model.Position.DateAnalysis;
import edu.cornell.cs.multilist.model.Position.SharedRemovalWarning;
import edu.cornell.cs.multilist.model.Sharing.Action;
import edu.cornell.cs.multilist.model.Sharing.Publication;
import edu.cornell.cs.multilist.model.Sharing.Snapshot;
import edu.cornell.cs.multilist.model.Sharing.Subscription;
import edu.cornell.cs.multilist.model.Sharing.SyncBatch;
import edu.cornell.cs.multilist.sharing.HttpRequest;
import edu.cornell.cs.multilist.sharing.Session;
import edu.cornell.cs.multilist.sharing.SharedLists;
import edu.cornell.cs.multilist.sharing.SharingProtocol;
import edu.cornell.cs.multilist.sharing.SharingClient;
import edu.cornell.cs.multilist.sharing.SyncCadence;
import edu.cornell.cs.multilist.sharing.SyncReport;
import edu.cornell.cs.multilist.sharing.SyncRun;
import edu.cornell.cs.multilist.sharing.Wire;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Calendar;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

public class MainActivity extends Activity {

	Model model;

	/** GUI-independent state */
	Position pos;

	LinearLayout outer;
	ScrollView scroller;
	//LinearLayout box;
	GridLayout grid;
	LinearLayout top_line, box, bottom_line;
	/** The rows shown, in order, which can show an item more than once. */
	List<Position.OutlineRow> rows;
	/** The view of each row, by its position in rows. */
	List<ViewGroup> rowPanes;
	/** The view of each item's first row, to scroll to. */
	Map<Item, ViewGroup> itemPanes;
	/** The row, by its position in rows, that each view with a context menu belongs to. */
	Map<View, Integer> rowOf;
	Button select_menu;
	ViewGroup copy_buffer;
	TextView edit_text;
	/** The shared list getting a new item typed into its last row, or null. Shared items are
	 *  created by a queued edit, so the row's name is not an item until it is committed. */
	private Item sharedDraftParent;
	private boolean sharedDraftOneShot;
	private String sharedDraftName = "";
	TextView notes;
	Button clear_date;
	private File pendingExport;
	private final Handler sharingHandler = new Handler(Looper.getMainLooper());
	private final ExecutorService sharingWorker = Executors.newSingleThreadExecutor();
	private boolean sharingBusy;
	private boolean sharingForeground;
	private boolean destroyed;
	private ProgressDialog sharingProgress;
	private final SyncCadence syncCadence = new SyncCadence();
	/** Whether the next sync should update Shared, and when one last did, in elapsed-realtime milliseconds, or -1. */
	private boolean sharedDue = true;
	private long lastShared = -1;
	/** How often an automatic sync updates Shared while it is in view, in milliseconds. */
	private static final long SHARED_INTERVAL = 60_000;
	private static final String FOLDER_NOT_SHARED = "Shared can't be shared itself.";
	private static final String FOLDER_ONLY_SHARED = "Shared holds only shared items. Share a list, or select shared items and add them here.";
	private final Runnable automaticSync = () -> syncShared(false);

	/** The file in the app's files directory that holds the saved checklists. */
	private static final String STATE_FILE = "checklists.json";
	/** Where saved checklists that cannot be read are kept. */
	private static final String UNREADABLE_STATE_FILE = "checklists-unreadable.json";
	/** The preference that held the checklists before they moved to STATE_FILE. */
	static final String PERSISTENT_STATE_KEY = "MultiList";
	/** Where legacy checklists that cannot be read are kept. */
	private static final String UNREADABLE_STATE_KEY = "MultiListUnreadable";
	static final String ENCODING_CHARSET = "ISO-8859-1";
	private static final String LAST_PUBLISH_SERVER_KEY = "lastPublishServer";
	private static final String PENDING_EXPORT_KEY = "pendingExport";
	private static final String LOCATION_KEY = "location";
	private static final int IMPORT_DOCUMENT = 1;
	private static final int EXPORT_DOCUMENT = 2;

	static final int selectedColor = Color.argb(255, 155, 147, 100),
			scrollerColor = Color.argb(255, 32, 32, 40),
			/** Things still to do: the arrows of items with incomplete kids, and unchecked boxes. */
			ikArrowColor = Color.argb(255, 32, 200, 255),
			/** Completed items, in the web app's muted gray for dark themes. */
			completedColor = Color.argb(255, 156, 163, 175),
			/** The boxes of late items, in the web app's red for dark themes. */
			lateColor = Color.argb(255, 252, 129, 129),
			/** The item that a search found, in a dark shade of the color of things still to do. */
			foundColor = Color.argb(255, 16, 72, 96),
			/** Annotations, in the web app's violet for dark themes. */
			annotationColor = Color.argb(255, 183, 148, 244);

	int md5(byte[] b) {
		MessageDigest md = null;
		try {
			md = MessageDigest.getInstance("MD5");
			md.update(b);
			byte[] res = md.digest();
			return res[0] + (res[1] << 8) + (res[2] << 16) + (res[3] << 24);
		} catch (NoSuchAlgorithmException e) {
			e.printStackTrace();
		}
		return 0;
	}

	@Override
	protected void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		// Sharing keys saved by earlier versions: servers now take sessions from signing in instead.
		getSharedPreferences("shared-editing", MODE_PRIVATE).edit().clear().apply();
		restoreState();
		boolean changed = model.assignIdentifiers();
		changed |= model.sharing().pruneDetached(model.root);
		if (changed) saveModel();
		if (savedInstanceState != null) {
			String filename = savedInstanceState.getString(PENDING_EXPORT_KEY);
			if (filename != null) pendingExport = new File(getCacheDir(), filename);
		}

		setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
		
		// outer : LL (V)
		//   top_line : LL (H)
		//   scroller : scrollview
		//   box: LL (V)
		//     grid: gridview
		//     notes: edittext
		//   bottom_line : LL (H)
		
		outer = new LinearLayout(this);
		outer.setOrientation(LinearLayout.VERTICAL);
		LinearLayout.LayoutParams outer_params = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT);
		outer.setLayoutParams(outer_params);
		scroller = new ScrollView(this);
		LinearLayout.LayoutParams scroller_params = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT);
		scroller_params.weight = 1.0f;
		scroller.setLayoutParams(scroller_params);
		scroller.setBackgroundColor(scrollerColor);
		
		top_line = new LinearLayout(this);
		bottom_line = new LinearLayout(this);
		add(outer,  top_line, scroller, bottom_line);
		
		box = new LinearLayout(this);
		box.setOrientation(LinearLayout.VERTICAL);
		add(scroller,  box);
		
		pos = new Position(model);
		if (savedInstanceState != null) {
			int[] location = savedInstanceState.getIntArray(LOCATION_KEY);
			if (location != null) pos.restoreLocation(location);
		}

		setup();
		setContentView(outer);
		if (Build.VERSION.SDK_INT >= 35) keepControlsInsideSystemBars();
	}

	/** Keep the checklist below the action bar and above navigation and keyboard controls. */
	private void keepControlsInsideSystemBars() {
		outer.setOnApplyWindowInsetsListener((view, insets) -> {
			Insets safeArea = insets.getInsets(WindowInsets.Type.systemBars()
					| WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
			view.setPadding(safeArea.left, safeArea.top, safeArea.right, safeArea.bottom);
			return insets;
		});
		outer.requestApplyInsets();
	}

	/**
	 * Load the saved checklists. Earlier versions saved them with Java serialization in the
	 * preferences; that state is read once and replaced by the JSON state file at the next save.
	 * If the saved state cannot be read, it is kept in a separate file and the app starts with an
	 * empty model whose note explains the problem.
	 */
	private void restoreState() {
		AtomicFile file = stateFile();
		if (file.getBaseFile().exists()) {
			try {
				model = IO.decodeState(new String(file.readFully(), StandardCharsets.UTF_8));
			} catch (IOException e) {
				model = unreadableState(e);
				file.getBaseFile().renameTo(new File(getFilesDir(), UNREADABLE_STATE_FILE));
			}
			return;
		}
		String legacy = getPreferences(MODE_PRIVATE).getString(PERSISTENT_STATE_KEY, null);
		if (legacy == null) {
			model = new Model(new Item());
			return;
		}
		try {
			model = IO.decodeLegacyState(ByteEncoder.decode(legacy));
		} catch (IOException e) {
			// The preferences keep the legacy state until a JSON save succeeds; move it aside.
			model = unreadableState(e);
			getPreferences(MODE_PRIVATE).edit().putString(UNREADABLE_STATE_KEY, legacy)
					.remove(PERSISTENT_STATE_KEY).commit();
		}
	}

	/** Return an empty model whose root note reports why the saved state could not be read. */
	private static Model unreadableState(IOException e) {
		Item root = new Item();
		root.setNote("Could not read the saved lists. They were kept on this device. " + e.getMessage());
		return new Model(root);
	}

	/** Return the file that holds the saved checklists. */
	private AtomicFile stateFile() {
		return new AtomicFile(new File(getFilesDir(), STATE_FILE));
	}

	@Override
	protected void onSaveInstanceState(Bundle savedState) {
		savedState.putIntArray(LOCATION_KEY, pos.location());
		if (pendingExport != null) savedState.putString(PENDING_EXPORT_KEY, pendingExport.getName());
	}

	@Override
	protected void onResume() {
		super.onResume();
		sharingForeground = true;
		recordSyncActivity();
	}

	@Override
	public void onUserInteraction() {
		super.onUserInteraction();
		recordSyncActivity();
		scheduleAutosave();
	}

	/** How long after a change the lists are saved, in milliseconds. */
	private static final long AUTOSAVE_DELAY = 10_000;

	/** The state last written to the state file, or null if none has been written since the app started. */
	private String savedState;

	/** Whether autosave is waiting to run. */
	private boolean autosaveScheduled;

	/** Save the lists, with the note being typed, if they changed since they were last saved. */
	private final Runnable autosave = () -> {
		autosaveScheduled = false;
		if (destroyed || model == null) return;
		Item current = pos.current();
		if (notes != null && !shared(current)) current.setNote(notes.getText().toString());
		if (!saveModel()) warn("Could not save the lists on this device.");
	};

	/** Save the lists AUTOSAVE_DELAY from now, if they have changed by then, unless a save is already waiting. */
	private void scheduleAutosave() {
		if (autosaveScheduled) return;
		autosaveScheduled = true;
		sharingHandler.postDelayed(autosave, AUTOSAVE_DELAY);
	}

	/** Refresh sooner when the user returns or interacts with the app. */
	private void recordSyncActivity() {
		syncCadence.interacted(SystemClock.elapsedRealtime());
		scheduleAutomaticSync();
	}

	@Override
	protected void onPause() {
		sharingForeground = false;
		sharingHandler.removeCallbacks(automaticSync);
		finishEditing();
		super.onPause();
	}

	@Override
	protected void onStop() {
		sharingHandler.removeCallbacks(autosave);
		autosaveScheduled = false;
		saveModel();
		super.onStop();
	}

	@Override
	protected void onDestroy() {
		destroyed = true;
		if (sharingProgress != null) sharingProgress.dismiss();
		sharingWorker.shutdownNow();
		super.onDestroy();
	}

	/**
	 * Save the current graph and the durable sharing queue together, unless they are as last saved.
	 * Return whether they are saved.
	 */
	private synchronized boolean saveModel() {
		AtomicFile file = stateFile();
		FileOutputStream out = null;
		String encoded;
		try {
			encoded = IO.encodeState(model);
			if (encoded.equals(savedState)) return true;
			out = file.startWrite();
			out.write(encoded.getBytes(StandardCharsets.UTF_8));
			file.finishWrite(out);
		} catch (IOException e) {
			if (out != null) file.failWrite(out);
			return false;
		}
		savedState = encoded;
		SharedPreferences prefs = getPreferences(MODE_PRIVATE);
		if (prefs.contains(PERSISTENT_STATE_KEY)) prefs.edit().remove(PERSISTENT_STATE_KEY).commit();
		return true;
	}

	/** Return whether this item belongs to a publication. */
	private boolean shared(Item item) {
		return item != null && model.sharing().subscription(item) != null;
	}

	/** Apply a local check-off or save an offline operation for a shared item. */
	private boolean setItemCompleted(Item item, boolean completed) {
		if (isFolder(item)) return false;
		if (!shared(item)) {
			boolean removed = pos.setCompleted(item, completed, AndroidDateFactory.now());
			if (removed) {
				saveModel();
				scheduleAutomaticSync();
			}
			return removed;
		}
		if (model.sharing().checkOff(pos.sharingView(item), item, completed)) {
			if (saveModel()) syncShared(false);
			else {
				scheduleAutomaticSync();
				warn("Could not save the pending check-off on this device.");
			}
		}
		return true;
	}

	/** Return a text field for a sharing dialog. */
	private EditText sharingField(String hint, int type) {
		EditText entry = new EditText(this);
		entry.setSingleLine(true);
		entry.setInputType(type);
		entry.setHint(hint);
		return entry;
	}

	/** Return whether item is Shared, which shows the lists the user has shared or added to it. */
	private boolean isFolder(Item item) {
		return model.sharing().isFolder(item);
	}

	/** Return whether Shared, if there is one, is the current item or one of its children. */
	private boolean folderInView() {
		Sharing.SharedFolder folder = model.sharing().getFolder();
		return folder != null && (pos.current() == folder.item || pos.current().hasKid(folder.item));
	}

	/** Save the session with the server at origin, and add Shared, which the next sync fills with the lists the account has shared. */
	private void signedIn(String origin, Session session) {
		saveSession(origin, session);
		if (model.sharing().createFolder(model.root, origin)) {
			sharedDue = true;
			saveModel();
			setup();
		}
		Toast.makeText(this, "Signed in as " + session.account.email + ".", Toast.LENGTH_SHORT).show();
	}

	/** Stop showing Shared, as when signing out, keeping it as a private list if some lists are only there. */
	private void dissolveFolder() {
		if (model.sharing().getFolder() == null) return;
		if (model.sharing().dissolveFolder(model.root)) pos.reconcileSharedChanges();
		saveModel();
		setup();
	}

	/** Publish the open checklist and copy its link using the system clipboard. */
	private void publishChecklist() {
		finishEditing();
		Item item = pos.current();
		if (isFolder(item)) {
			warn(FOLDER_NOT_SHARED);
			return;
		}
		Subscription existing = model.sharing().publishedRoot(item);
		if (existing != null) {
			copyShareLink(existing.url);
			return;
		}
		if (shared(item)) {
			withSession(() -> publishExistingItem(item));
			return;
		}
		if (item == model.root) {
			warn("Open the list you want to share.");
			return;
		}
		String home = model.sharing().home();
		AlertDialog.Builder confirm = new AlertDialog.Builder(this).setTitle("Share list")
				.setMessage("Anyone with the link can see and change this list.")
				.setNegativeButton(android.R.string.cancel, null);
		if (home != null) {
			// Lists from this device are already shared on one server, the only one it may use.
			confirm.setPositiveButton("Share", (dialog, button) -> sharePrivateItem(item, home)).show();
			return;
		}
		EditText address = sharingField("Server address", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
		SharedPreferences preferences = getPreferences(MODE_PRIVATE);
		address.setText(preferences.getString(LAST_PUBLISH_SERVER_KEY, ""));
		address.setSelection(address.length());
		confirm.setView(address).setPositiveButton("Share", (dialog, button) -> {
			try {
				String site = SharingClient.origin(address.getText().toString());
				preferences.edit().putString(LAST_PUBLISH_SERVER_KEY, site).apply();
				sharePrivateItem(item, site);
			} catch (IOException e) {
				warn(e.getMessage());
			}
		}).show();
	}

	/** Publish the private item on the server at site, signing in there first if need be. */
	private void sharePrivateItem(Item item, String site) {
		try {
			model.sharing().checkServer(site);
		} catch (Warning e) {
			warn(e.getMessage());
			return;
		}
		if (sessionToken(site) == null) {
			requestSignIn(site, "Sign in to share this list.", () -> publishPrivateItem(item, site));
		} else {
			publishPrivateItem(item, site);
		}
	}

	/** Publish the private item on the server at site, in this device's session there. */
	private void publishPrivateItem(Item item, String site) {
		if (sharingBusy) {
			warn("Sharing is busy. Try again shortly.");
			return;
		}
		try {
			model.sharing().checkServer(site);
			Publication local = model.sharing().preparePublish(item);
			String link = SharingClient.link(site, item.id());
			if (!saveModel()) throw new IOException("Could not save the list on this device.");
			String token = sessionToken(site);
			submitSharing(() -> inSession(site, () -> SharingClient.publish(link, token, local.snapshot)), snapshot -> {
				model.sharing().acceptPublication(link, local, snapshot);
				model.sharing().noteShared(item);
				if (!saveModel()) throw new IOException("Could not save the publication on this device.");
				setup();
				copyShareLink(link);
			}, true, true);
		} catch (IOException | Warning e) {
			warn(e.getMessage());
		}
	}

	/** Publish a child using its existing server UUID and copy its own URL. */
	private void publishExistingItem(Item item) {
		if (sharingBusy) {
			warn("Sharing is busy. Try again shortly.");
			return;
		}
		Sharing sharing = model.sharing();
		if (sharing.subscription(item) == null) {
			warn("This item is no longer shared.");
			return;
		}
		String home = sharing.home();
		String link = SharingClient.link(home, item.id());
		String token = sessionToken(home);
		submitSharing(() -> inSession(home, () -> SharingClient.publishExisting(link, token)), snapshot -> {
			Item root = sharing.open(model.root, link, snapshot);
			if (root != null) sharing.noteShared(root);
			if (!saveModel()) throw new IOException("Could not save the publication on this device.");
			setup();
			copyShareLink(link);
		}, true, true);
	}

	/**
	 * Open a shared list as a child of the current list. Under a shared list, the link is queued
	 * for the server, so everyone who shares that list sees it.
	 */
	private void openSharedChecklist() {
		finishEditing();
		Item parent = pos.current();
		if (isFolder(parent)) {
			warn(FOLDER_ONLY_SHARED);
			return;
		}
		Subscription view = shared(parent) ? pos.sharingView(parent) : null;
		if (shared(parent) && view == null) {
			warn("The shared item is no longer available.");
			return;
		}
		EditText input = sharingField("Link", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
		new AlertDialog.Builder(this).setTitle("Open shared list").setView(input)
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton("Open", (dialog, button) -> {
					if (sharingBusy) {
						warn("Sharing is busy. Try again shortly.");
						return;
					}
					try {
						String entered = input.getText().toString().trim();
						String site = SharingClient.originOfLink(entered);
						String link = SharingClient.link(site, Id.parse(entered.substring(entered.lastIndexOf('/') + 1)));
						model.sharing().checkServer(site);
						submitSharing(() -> SharingClient.fetch(link), snapshot -> {
							Item root = model.sharing().open(model.root, link, snapshot);
							if (view == null) {
								model.sharing().attach(parent, root);
							} else if (!parent.hasKid(root)) {
								if (!model.sharing().canLink(view, parent, root)) throw new Warning(CANNOT_LINK);
								model.sharing().queueEdit(view, SyncEdit.add(Id.random(),
										parent.id(), root.id(), Id.random()));
							}
							if (!saveModel()) throw new IOException("Could not save the attachment on this device.");
							pos.moveDownTo(root);
							setup();
						}, true, true);
					} catch (IOException | Warning e) {
						warn(e.getMessage());
					}
				}).show();
	}

	/** Ask, then stop syncing with the sharing server, keeping the lists here as private lists. */
	private void disconnectFromServer() {
		finishEditing();
		String server = model.sharing().home();
		if (server == null) {
			warn("This device is not sharing lists with a server.");
			return;
		}
		new AlertDialog.Builder(this).setTitle("Disconnect from server?")
				.setMessage("This device will stop syncing with " + server + ". Your lists stay here as"
						+ " private lists, and others keep their shared copies. Afterwards you can share"
						+ " with another server. To sync a list with this server again, open its link"
						+ " or share it again.")
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton("Disconnect", (dialog, button) -> {
					if (sharingBusy) {
						warn("Sharing is busy. Try again shortly.");
						return;
					}
					try {
						model.sharing().disconnect();
						if (model.sharing().dissolveFolder(model.root)) pos.reconcileSharedChanges();
						if (!saveModel()) warn("Could not save the change on this device.");
						setup();
						Toast.makeText(this, "Disconnected from " + server + ".", Toast.LENGTH_SHORT).show();
					} catch (Warning e) {
						warn(e.getMessage());
					}
				}).show();
	}

	/** Place the share URL on the clipboard. */
	private void copyShareLink(String link) {
		ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
		clipboard.setPrimaryClip(ClipData.newPlainText("MultiList link", link));
		Toast.makeText(this, "List link copied.", Toast.LENGTH_SHORT).show();
	}

	/** The autofill hint for a new password, as androidx.autofill.HintConstants names it. */
	private static final String NEW_PASSWORD_HINT = "newPassword";

	/** The preferences that keep this device's sessions: by server origin, the token, and the email address after a tab. */
	private static final String SESSIONS = "sessions";

	/** Return the token of this device's session with the server at origin, or null if there is none. */
	private String sessionToken(String origin) {
		return origin == null ? null : getSharedPreferences(SESSIONS, MODE_PRIVATE).getString(origin, null);
	}

	/** Return the token of the session with the server of the shared lists, or null if there is none. */
	private String sessionToken() {
		return sessionToken(model.sharing().home());
	}

	/** Return the email address of the account of the session with the server at origin, or null. */
	private String sessionEmail(String origin) {
		return getSharedPreferences(SESSIONS, MODE_PRIVATE).getString(origin + "\temail", null);
	}

	private void saveSession(String origin, Session session) {
		getSharedPreferences(SESSIONS, MODE_PRIVATE).edit().putString(origin, session.token)
				.putString(origin + "\temail", session.account.email).apply();
	}

	/** Forget the session with the server at origin. The email address stays, to fill in when signing in again. */
	private void removeSession(String origin) {
		getSharedPreferences(SESSIONS, MODE_PRIVATE).edit().remove(origin).apply();
	}

	/** A request to the server that may find the session ended. */
	private interface SessionRequest<T> {
		T call() throws IOException;
	}

	/** Make request, forgetting the session with the server at origin if the server no longer accepts it. */
	private <T> T inSession(String origin, SessionRequest<T> request) throws IOException {
		try {
			return request.call();
		} catch (SharingClient.SignInRequired e) {
			removeSession(origin);
			throw e;
		}
	}

	/** Run edit, which adds to the shared lists, once the user has signed in to their server. */
	private void withSession(Runnable edit) {
		String origin = model.sharing().home();
		if (origin == null) {
			warn("Open or share a list first.");
		} else if (sessionToken(origin) != null) {
			edit.run();
		} else {
			requestSignIn(origin, "Sign in to add to shared lists.", edit);
		}
	}

	/**
	 * Ask the user to sign in to the server at origin, saying why with reason, and run after once
	 * they have. Creating an account happens in the server's web app, in the browser.
	 */
	private void requestSignIn(String origin, String reason, Runnable after) {
		EditText email = sharingField("Email address",
				InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
		String known = sessionEmail(origin);
		if (known != null) email.setText(known);
		EditText password = sharingField("Password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
		// Let password managers fill in the account.
		email.setAutofillHints(View.AUTOFILL_HINT_USERNAME, View.AUTOFILL_HINT_EMAIL_ADDRESS);
		password.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
		email.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES);
		password.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_YES);
		Button create = new Button(this, null, android.R.attr.borderlessButtonStyle);
		create.setText("Create an account in the browser");
		create.setOnClickListener(view -> {
			try {
				startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(SharingProtocol.signUpPage(origin))));
				Toast.makeText(this, "Create your account in the browser, then sign in here.", Toast.LENGTH_LONG).show();
			} catch (ActivityNotFoundException e) {
				warn("Open " + SharingProtocol.signUpPage(origin) + " in a browser to create an account.");
			}
		});
		Button forgot = new Button(this, null, android.R.attr.borderlessButtonStyle);
		forgot.setText("Forgot password?");
		LinearLayout fields = new LinearLayout(this);
		fields.setOrientation(LinearLayout.VERTICAL);
		add(fields, email, password, forgot, create);
		AlertDialog signIn = new AlertDialog.Builder(this).setTitle("Sign in").setMessage(reason + "\n\n" + origin)
				.setView(fields).setNegativeButton(android.R.string.cancel, null)
				.setNeutralButton("Use a code", (dialog, button) -> requestCodeSignIn(origin, after))
				.setPositiveButton("Sign in", (dialog, button) -> {
					if (sharingBusy) {
						warn("Sharing is busy. Try again shortly.");
						return;
					}
					String address = email.getText().toString().trim();
					String secret = password.getText().toString();
					submitSharing(() -> SharingClient.signIn(origin, address, secret), session -> {
						signedIn(origin, session);
						after.run();
					}, true, true);
				}).show();
		forgot.setOnClickListener(view -> {
			signIn.dismiss();
			requestPasswordReset(origin, email.getText().toString().trim(), after);
		});
	}

	/**
	 * Ask for the email address of an account on the server at origin, starting with address, and
	 * have the server email it a password reset code; then ask for the code and a new password,
	 * sign in with them, and run after.
	 */
	private void requestPasswordReset(String origin, String address, Runnable after) {
		EditText email = sharingField("Email address",
				InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
		email.setText(address);
		new AlertDialog.Builder(this).setTitle("Reset password")
				.setMessage("Enter the email address of your account, and you will be emailed a code for choosing a new password.")
				.setView(email).setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton("Send code", (dialog, button) -> {
					if (sharingBusy) {
						warn("Sharing is busy. Try again shortly.");
						return;
					}
					String entered = email.getText().toString().trim();
					submitSharing(() -> {
						SharingClient.forgotPassword(origin, entered);
						return entered;
					}, sent -> requestResetCode(origin, sent, after), true, true);
				}).show();
	}

	/**
	 * Ask for the password reset code that the server at origin emailed to address and a new
	 * password, sign in with them, and run after. A wrong code asks again.
	 */
	private void requestResetCode(String origin, String address, Runnable after) {
		EditText code = sharingField("Code", InputType.TYPE_CLASS_NUMBER);
		EditText password = sharingField("New password, at least 8 characters",
				InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
		password.setAutofillHints(NEW_PASSWORD_HINT);
		LinearLayout fields = new LinearLayout(this);
		fields.setOrientation(LinearLayout.VERTICAL);
		add(fields, code, password);
		new AlertDialog.Builder(this).setTitle("Choose a new password")
				.setMessage("If an account uses " + address + ", a code is on its way to it. It can take a minute to "
						+ "arrive; check any spam folder too. Resetting your password signs you out on your other devices.")
				.setView(fields).setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton("Reset password", (dialog, button) -> {
					if (sharingBusy) {
						warn("Sharing is busy. Try again shortly.");
						return;
					}
					String entered = code.getText().toString();
					String secret = password.getText().toString();
					submitSharing(() -> {
						try {
							return SharingClient.resetPassword(origin, address, entered, secret);
						} catch (IOException e) {
							return e;
						}
					}, result -> {
						if (result instanceof Session) {
							signedIn(origin, (Session) result);
							Toast.makeText(this, "Your password is reset.", Toast.LENGTH_SHORT).show();
							after.run();
						} else {
							warn(((IOException) result).getMessage());
							requestResetCode(origin, address, after);
						}
					}, true, true);
				}).show();
	}

	/**
	 * Ask for the current password of the account of the session token with the server at origin
	 * and a new one, and change it. A wrong current password asks again.
	 */
	private void changePassword(String origin, String token) {
		EditText current = sharingField("Current password", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
		EditText password = sharingField("New password, at least 8 characters",
				InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
		current.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
		password.setAutofillHints(NEW_PASSWORD_HINT);
		LinearLayout fields = new LinearLayout(this);
		fields.setOrientation(LinearLayout.VERTICAL);
		add(fields, current, password);
		new AlertDialog.Builder(this).setTitle("Change password").setMessage("Your other devices stay signed in.")
				.setView(fields).setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton("Change password", (dialog, button) -> {
					if (sharingBusy) {
						warn("Sharing is busy. Try again shortly.");
						return;
					}
					String old = current.getText().toString();
					String secret = password.getText().toString();
					submitSharing(() -> {
						try {
							inSession(origin, () -> {
								SharingClient.changePassword(origin, token, old, secret);
								return null;
							});
							return null;
						} catch (SharingClient.SignInRequired e) {
							throw e;
						} catch (IOException e) {
							return e;
						}
					}, failure -> {
						if (failure == null) {
							Toast.makeText(this, "Your password is changed.", Toast.LENGTH_SHORT).show();
						} else {
							warn(failure.getMessage());
							changePassword(origin, token);
						}
					}, true, true);
				}).show();
	}

	/** Ask for a pairing code from a device signed in to the server at origin, sign in with it, and run after. */
	private void requestCodeSignIn(String origin, Runnable after) {
		EditText code = sharingField("Code", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
				| InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
		new AlertDialog.Builder(this).setTitle("Sign in with a code")
				.setMessage("On a device that is signed in, such as the web app, choose Account…, then "
						+ "Sign in on another device, and enter the code it shows.")
				.setView(code).setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton("Sign in", (dialog, button) -> {
					if (sharingBusy) {
						warn("Sharing is busy. Try again shortly.");
						return;
					}
					String entered = code.getText().toString();
					submitSharing(() -> SharingClient.redeem(origin, entered), session -> {
						signedIn(origin, session);
						after.run();
					}, true, true);
				}).show();
	}

	/** Show a pairing code that signs another device in to the account of the session token with the server at origin. */
	private void pairDevice(String origin, String token) {
		if (sharingBusy) {
			warn("Sharing is busy. Try again shortly.");
			return;
		}
		submitSharing(() -> inSession(origin, () -> SharingClient.pair(origin, token)), pairing ->
				new AlertDialog.Builder(this).setTitle("Sign in on another device")
						.setMessage("On the other device, choose Sign in, then Use a code, and enter this code within "
								+ pairing.minutes + " minutes. It works once.\n\n" + pairing.code)
						.setPositiveButton(android.R.string.ok, null).show(), true, true);
	}

	/** Show the account signed in to on the server of the shared lists, offering to sign out; or offer to sign in. */
	private void showAccount() {
		finishEditing();
		String origin = model.sharing().home();
		if (origin == null) origin = getPreferences(MODE_PRIVATE).getString(LAST_PUBLISH_SERVER_KEY, null);
		if (origin == null) {
			warn("Share a list to choose a server, which then asks you to sign in.");
			return;
		}
		String token = sessionToken(origin);
		if (token == null) {
			requestSignIn(origin, "Sign in to share lists and add to them.", () -> {});
			return;
		}
		if (sharingBusy) {
			warn("Sharing is busy. Try again shortly.");
			return;
		}
		String server = origin;
		submitSharing(() -> inSession(server, () -> SharingClient.account(server, token)), account -> {
			Button change = new Button(this, null, android.R.attr.borderlessButtonStyle);
			change.setText("Change password");
			AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Account")
					.setMessage("Signed in to " + server + " as " + account.email + ". Your shared items use "
							+ size(account.used) + " of your " + size(account.quota) + ".")
					.setView(change)
					.setNegativeButton("Sign out", (shown, button) -> signOut(server, token))
					.setNeutralButton("Sign in elsewhere", (shown, button) -> pairDevice(server, token))
					.setPositiveButton(android.R.string.ok, null)
					.show();
			change.setOnClickListener(view -> {
				dialog.dismiss();
				changePassword(server, token);
			});
		}, true, true);
	}

	/** Forget the session token with the server at origin, and ask the server to end it. */
	private void signOut(String origin, String token) {
		removeSession(origin);
		Sharing.SharedFolder folder = model.sharing().getFolder();
		if (folder != null && folder.origin.equals(origin)) dissolveFolder();
		Toast.makeText(this, "Signed out.", Toast.LENGTH_SHORT).show();
		sharingWorker.execute(() -> {
			try {
				SharingClient.signOut(origin, token);
			} catch (IOException e) {
				// The server ends unused sessions after a year.
			}
		});
	}

	/** Describe a number of bytes for the user. */
	private static String size(long bytes) {
		return bytes < 1024 * 1024 ? ((bytes + 1023) / 1024) + " KB"
				: String.format(java.util.Locale.getDefault(), "%.1f MB", bytes / (1024.0 * 1024));
	}

	/** Save the preview before the network worker may send its action. */
	private void saveSharedEdit() {
		if (!saveModel()) warn("Could not save the pending edit on this device.");
		else syncShared(false);
		scheduleAutomaticSync();
	}

	/** Queue one edit and refresh the visible preview. */
	private void queueSharedEdit(Item item, SyncEdit edit) {
		try {
			Subscription subscription = pos.sharingView(item);
			if (subscription == null) throw new Warning("The shared item is no longer available.");
			model.sharing().queueEdit(subscription, edit);
			saveSharedEdit();
			setup();
		} catch (Warning e) {
			warn(e.getMessage());
		}
	}

	/** Start typing a new item into the last row of the shared list parent. */
	private void startSharedDraft(Item parent, boolean oneShot) {
		if (pos.current() != parent) return;
		sharedDraftParent = parent;
		sharedDraftOneShot = oneShot;
		sharedDraftName = "";
		setup();
	}

	/** Create the typed item, if it has a name, in one shared action. */
	private void finishSharedDraft() {
		Item parent = sharedDraftParent;
		if (parent == null) return;
		String name = sharedDraftName.trim();
		sharedDraftParent = null;
		sharedDraftName = "";
		if (name.isEmpty()) setup();
		else queueSharedEdit(parent, SyncEdit.create(Id.random(),
				Id.random(), parent.id(), Id.random(),
				name, "", null, sharedDraftOneShot));
	}

	/** Add the row for the item being typed into the shared list, after row i. */
	private void setupSharedDraftRow(int i) {
		LinearLayout row = new LinearLayout(this);
		LinearLayout area = new LinearLayout(this);
		area.setMinimumWidth(180);
		CheckBox cb = new CheckBox(this);
		cb.setEnabled(false);
		EditText field = new EditText(this);
		field.setSingleLine(true);
		field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
				| InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
		field.setImeOptions(EditorInfo.IME_ACTION_DONE);
		field.setHint(sharedDraftOneShot ? "One-shot item" : "New item");
		field.setMinEms(8);
		field.setText(sharedDraftName);
		field.setSelection(sharedDraftName.length());
		field.addTextChangedListener(new TextWatcher() {
			@Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
			@Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
			@Override public void afterTextChanged(Editable text) { sharedDraftName = text.toString(); }
		});
		field.setOnEditorActionListener((view, action, event) -> {
			finishSharedDraft();
			return true;
		});
		add(area, cb);
		area.addView(field, fillWidth());
		row.addView(area, fillWidth());
		grid.addView(row, nameCell(i));
		edit_text = field;
	}

	/** Edit one shared text field while preserving the value originally shown. */
	private void editSharedText(Item item, String field) {
		boolean name = field.equals("name");
		String before = name ? item.name() : item.note();
		EditText input = new EditText(this);
		input.setInputType(InputType.TYPE_CLASS_TEXT | (name ? 0 : InputType.TYPE_TEXT_FLAG_MULTI_LINE));
		input.setText(before);
		new AlertDialog.Builder(this).setTitle(name ? "Edit name" : "Edit note").setView(input)
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton("Save", (dialog, button) -> {
					String after = input.getText().toString();
					if (after.equals(before)) return;
					Runnable edit = () -> queueSharedEdit(item, SyncEdit.content(Id.random(),
							item.id(), field, before, after));
					if (Wire.textBytes(after) > Wire.textBytes(before)) withSession(edit);
					else edit.run();
				}).show();
	}

	/** Set a due date in the private model or through the shared action queue. */
	private void setItemDueDate(Item item, Long before, Long after) {
		if (SyncEdit.sameDue(before, after)) return;
		if (shared(item)) {
			queueSharedEdit(item, SyncEdit.due(Id.random(), item.id(), before, after));
		} else {
			item.setDueDate(after == null ? null : AndroidDateFactory.create(after));
		}
	}

	private static final String CANNOT_LINK =
			"Only shared items can be added to a shared list, and not inside themselves.";

	/** Link the selected shared items, from this or another shared list, under the shared [parent]. */
	private void addSharedLinks(Item parent, Collection<Item> children) {
		Subscription subscription = pos.sharingView(parent);
		if (subscription == null) return;
		for (Item child : children) {
			if (!model.sharing().canLink(subscription, parent, child)) {
				warn(CANNOT_LINK);
				return;
			}
		}
		try {
			for (Item child : children) {
				if (parent.hasKid(child)) continue;
				model.sharing().queueEdit(subscription, SyncEdit.add(Id.random(),
						parent.id(), child.id(), Id.random()));
			}
			saveSharedEdit();
			setup();
		} catch (Warning e) {
			warn(e.getMessage());
		}
	}

	/** Unlink the observed shared attachments or use the existing private removal flow. */
	private void removeItems(Item parent, Collection<Item> children) {
		removeItems(parent, children, Collections.emptyList());
	}

	/**
	 * Remove children from parent, the last item of route, whose items lead down from a child of
	 * the current item, or the current item itself if route is empty.
	 */
	private void removeItems(Item parent, Collection<Item> children, List<Item> route) {
		for (Item child : children) {
			if (isFolder(child)) {
				warn("Shared can't be removed. Sign out to remove it.");
				return;
			}
		}
		Subscription subscription = pos.sharingView(parent);
		if (subscription == null) {
			removeLocalItems(parent, children, route, false);
			return;
		}
		try {
			for (Item child : children) {
				if (!parent.hasKid(child)) continue;
				for (Id linkId : parent.linkIds(child)) {
					model.sharing().queueEdit(subscription,
							SyncEdit.remove(Id.random(), parent.id(), linkId));
				}
			}
			saveSharedEdit();
			setup();
		} catch (Warning e) {
			warn(e.getMessage());
		}
	}

	/** Show rejected shared edits saved on this phone. */
	private void reviewSharedEdits() {
		List<Subscription> subscriptions = new ArrayList<>(model.sharing().subscriptions());
		StringBuilder summary = new StringBuilder();
		for (Subscription subscription : subscriptions) {
			for (SyncEdit draft : subscription.drafts()) {
				if (summary.length() != 0) summary.append("\n\n");
				Item item = null;
				for (Item candidate : model.root.reachableItems()) {
					if (candidate.id().equals(draft.target())) { item = candidate; break; }
				}
				String label = item == null ? "Unavailable item" : item.name();
				switch (draft.kind) {
					case CREATE: summary.append("New item: ").append(draft.name); break;
					case CONTENT: summary.append(label).append(" — ").append(draft.field).append(": ")
							.append(draft.after); break;
					case DUE: summary.append(label).append(" — due: ").append(draft.afterDue == null
							? "none" : pos.dateString(AndroidDateFactory.create(draft.afterDue))); break;
					case ADD: summary.append("Link under ").append(label); break;
					case REMOVE: summary.append("Unlink from ").append(label); break;
				}
			}
		}
		if (summary.length() == 0) {
			Toast.makeText(this, "No saved shared edits.", Toast.LENGTH_SHORT).show();
			return;
		}
		new AlertDialog.Builder(this).setTitle("Saved shared edits").setMessage(summary)
				.setPositiveButton(android.R.string.ok, null)
				.setNeutralButton("Clear", (dialog, button) -> {
					for (Subscription subscription : subscriptions) subscription.clearDrafts();
					saveModel();
				}).show();
	}

	/** Refresh or send pending edits when the app is active or the user asks. */
	private void syncShared(boolean manual) {
		if (destroyed || !sharingForeground) return;
		if (sharingBusy) {
			if (manual) Toast.makeText(this, "Sync is already in progress.", Toast.LENGTH_SHORT).show();
			return;
		}
		sharingHandler.removeCallbacks(automaticSync);
		long now = SystemClock.elapsedRealtime();
		if (!manual && syncCadence.delay(now) > 0) {
			scheduleAutomaticSync();
			return;
		}
		Collection<Subscription> eligible = manual ? model.sharing().subscriptions()
				: model.sharing().subscriptionsInView(pos.current());
		List<SyncBatch> requests = model.sharing().syncPlan(eligible, 64);
		String home = model.sharing().home();
		String token = sessionToken(home);
		// Signed in before Shared existed, or Shared was lost with a restored backup: add it.
		if (home != null && token != null && model.sharing().createFolder(model.root, home)) {
			sharedDue = true;
			saveModel();
			setup();
		}
		boolean folderDue = manual || sharedDue || (folderInView() && (lastShared < 0 || now - lastShared >= SHARED_INTERVAL));
		SharedLists shared = SharedLists.plan(model.sharing(), token, folderDue);
		if (requests.isEmpty() && shared == null) {
			if (manual) Toast.makeText(this, "No shared lists yet.", Toast.LENGTH_SHORT).show();
			return;
		}
		if (shared != null) {
			lastShared = now;
			sharedDue = false;
		}
		syncCadence.attempted(now);
		if (!requests.isEmpty() && !requests.get(0).actions().isEmpty() && !saveModel()) {
			if (manual) warn("Could not save the pending edits on this device.");
			scheduleAutomaticSync();
			return;
		}
		submitSharing(() -> synchronize(new SyncRun(requests, token, shared)), run -> {
			// The server no longer accepts the session, so later syncs go without it, and without Shared.
			if (run.getSignedOut() && token != null && token.equals(sessionToken(home))) {
				removeSession(home);
				if (model.sharing().dissolveFolder(model.root)) pos.reconcileSharedChanges();
			}
			SyncReport report = run.finish(model.sharing(), model.root);
			String warning = report.warning(manual);
			if (report.changed) {
				boolean viewChanged = pos.reconcileSharedChanges();
				if (!saveModel() && manual && !report.conflict) {
					warning = "Could not save the synced lists on this device.";
				}
				if (viewChanged || (!pos.isEditing() && sharedDraftParent == null && !notes.hasFocus())) setup();
			}
			if (warning != null && manual && report.getSignInNeeded() && home != null) {
				requestSignIn(home, warning, () -> {});
			} else if (warning != null) warn(warning);
			else if (report.notice(manual) != null) {
				Toast.makeText(this, report.notice(manual), Toast.LENGTH_SHORT).show();
			}
		}, false, manual);
	}

	/** Schedule an automatic refresh only while a shared item is visible in the view's subtree. */
	private void scheduleAutomaticSync() {
		sharingHandler.removeCallbacks(automaticSync);
		if (!destroyed && sharingForeground && !sharingBusy && pos != null
				&& (!model.sharing().subscriptionsInView(pos.current()).isEmpty() || folderInView())) {
			sharingHandler.postDelayed(automaticSync, syncCadence.delay(SystemClock.elapsedRealtime()));
		}
	}

	/** Send the requests of run in order and return it. */
	private static SyncRun synchronize(SyncRun run) {
		for (HttpRequest request = run.next(); request != null; request = run.next()) {
			try {
				SharingClient.Response response = SharingClient.send(request);
				run.receive(response.status, response.body);
			} catch (IOException e) {
				run.fail();
			}
		}
		return run;
	}

	/** Run network I/O off the UI thread and apply the result to the same model. */
	private <T> void submitSharing(Callable<T> job, SharingResult<T> result, boolean progress, boolean report) {
		sharingBusy = true;
		Model requestedModel = model;
		if (progress) sharingProgress = ProgressDialog.show(this, "", "Connecting…", true, false);
		sharingWorker.execute(() -> {
			try {
				T value = job.call();
				sharingHandler.post(() -> {
					finishSharingRequest();
					if (destroyed || model != requestedModel) return;
					try {
						result.apply(value);
					} catch (Exception e) {
						if (report) warn(e.getMessage());
					} finally {
						scheduleAutomaticSync();
					}
				});
			} catch (Exception e) {
				sharingHandler.post(() -> {
					finishSharingRequest();
					if (!destroyed && report) warn(e.getMessage());
					scheduleAutomaticSync();
				});
			}
		});
	}

	/** Release the UI associated with a network request. */
	private void finishSharingRequest() {
		sharingBusy = false;
		if (sharingProgress != null) {
			if (!destroyed) sharingProgress.dismiss();
			sharingProgress = null;
		}
	}

	/** UI callback for a completed sharing request. */
	private interface SharingResult<T> {
		void apply(T result) throws Exception;
	}

    /** Set up all the views for the current model and position.
     */
	private void setup() {
		// Every change ends by showing it again, including changes that a sync brings.
		scheduleAutosave();

		box.removeAllViews();

		rowPanes = new ArrayList<>();
		itemPanes = new HashMap<>();
		rowOf = new HashMap<>();
		
		setup_top_line();
		setup_item_rows();
		box.addView(grid, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
				LinearLayout.LayoutParams.WRAP_CONTENT));
	
		if (pos.current().isRoot() || !pos.current().isComplete() || shared(pos.current()))
			box.addView(setup_due_date());
		box.addView(setup_notes());
		for (Item annotation : pos.annotations()) box.addView(annotationView(annotation));

		setup_bottom_line();

		/* bring up soft keyboard -- why doesn't this work? */
		if (pos.isEditing() || sharedDraftParent == pos.current()) {
			edit_text.requestFocus();
			InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
			imm.showSoftInput(edit_text, InputMethodManager.SHOW_IMPLICIT);
			// edit_text.setShowSoftInputOnFocus(true); // API 21...

			getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
					| WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
			edit_text.requestFocus();
		}
		scheduleAutomaticSync();
	}

	private void setup_bottom_line() {
		bottom_line.removeAllViews();
		Button b1 = new Button(this);
		b1.setText("+1");
		b1.setOnClickListener(new OnClickListener() {
			@Override
			public void onClick(View v) {
				newKid(true);
			}
		});
		Button b = new Button(this);
		b.setText("+∞");
		b.setOnClickListener(new OnClickListener() {
			@Override
			public void onClick(View v) {
				newKid(false);
			}
		});
		add(bottom_line, b1, b);
		if (pos.isCopying())
			bottom_line.addView(setup_copy_buffer());
	}

	private View setup_copy_buffer() {
		assert pos.isCopying();

		TextView s = new TextView(this);
		s.setText("selected: ");
		s.setTextColor(Color.WHITE);
		TextView t = new TextView(this);
		t.setText(pos.copybufferDesc());
		t.setTextColor(Color.WHITE);

		LinearLayout row = new LinearLayout(this);
		row.setBackgroundColor(selectedColor);
		add(row, s, t);
		Button b = new Button(this);
		b.setText("≡");
		b.setBackgroundColor(Color.TRANSPARENT);
		b.setOnClickListener(new OnClickListener() {
			@Override
			public void onClick(View v) {
				PopupMenu m = new PopupMenu(MainActivity.this, v);
				m.getMenu().add("clear");
				m.getMenu().add("check");
				m.getMenu().add("uncheck");
				m.getMenu().add("paste");
				m.getMenu().add("remove");
				m.show();
				m.setOnMenuItemClickListener(new OnMenuItemClickListener() {
					@Override
					public boolean onMenuItemClick(MenuItem item) {
						String it = item.getTitle().toString();
						return do_selection_op(it);
					}
				});
			}
		});
		add(row, b);
		// registerForContextMenu(row);

		t.setPadding(5, 5, 5, 5);
		row.setPadding(0, 10, 0, 0);
		return row;
	}

	private boolean do_selection_op(String it) {
		if (it.equals("clear")) {
			finishEditing();
			pos.stopCopying();
			setup();
			return true;
		} else if (it.equals("paste")) {
			for (Item k : pos.copyBuffer()) {
				if (isFolder(k)) {
					warn("Shared can't be added to other lists.");
					return true;
				}
			}
			if (isFolder(pos.current())) {
				// Shared lists added to Shared appear there on every device the user signs in to.
				finishEditing();
				try {
					model.sharing().addToFolder(new ArrayList<>(pos.copyBuffer()));
				} catch (Warning w) {
					warn(w.getMessage());
					return true;
				}
				sharedDue = true;
				if (!saveModel()) warn("Could not save the change on this device.");
				scheduleAutomaticSync();
				setup();
				return true;
			}
			if (shared(pos.current())) {
				Item parent = pos.current();
				List<Item> children = new ArrayList<>(pos.copyBuffer());
				withSession(() -> addSharedLinks(parent, children));
				return true;
			}
			try {
				pos.doCopy();
				setup();
			} catch (Warning w) {
				warn(w.getMessage());
			}
			return true;
		} else if (it.equals("remove")) {
			removeItems(pos.current(), new ArrayList<>(pos.copyBuffer()));
			return true;
		} else if (it.equals("check")) {
			finishEditing();
			for (Item k : pos.copyBuffer())
				setItemCompleted(k, false);
			setup();
			return true;
		} else if (it.equals("uncheck")) {
			finishEditing();
			for (Item k : pos.copyBuffer())
				setItemCompleted(k, true);
			setup();
			return true;
		}
		return false;
	}

	private View setup_notes() {
		notes = new EditText(this);
		Item item = pos.current();
		notes.setText(item.note());
		if (shared(item)) {
			notes.setFocusable(false);
			notes.setOnClickListener(v -> editSharedText(item, "note"));
		}
		//notes.setInputType(InputType.TYPE_TEXT_FLAG_AUTO_CORRECT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
		// XXX somehow calling setInputType turns OFF multiline input
		notes.clearFocus();
		//notes.setLayoutParams(new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)); // not needed
		return notes;
	}

	private void set_due_date(TextView d) {
		ItemDate id = pos.current().dueDate();
		String ds = id == null ? "none" : pos.dateString(id);
		d.setText("Due: " + ds);
		if (id == null)
			clear_date.setVisibility(View.INVISIBLE);
		else
			clear_date.setVisibility(View.VISIBLE);
	}

	private View setup_due_date() {
		final LinearLayout result = new LinearLayout(this);
		result.setOrientation(LinearLayout.VERTICAL);
		LinearLayout h = new LinearLayout(this);
		clear_date = new Button(this);
		clear_date.setText("clear");
		clear_date.setTextSize(12);

		// LayoutParams params = new LayoutParams();
		// params.setMargins(0, 0, 0, 20);
		// clear_date.setLayoutParams(params);
		final TextView d = new TextView(this);
		set_due_date(d);
		Space sp = new Space(this);
		sp.setMinimumWidth(50);
		add(h, d, sp, clear_date);
		add(result, h);
		final Item target = pos.current();
		final Calendar cal = Calendar.getInstance();
		if (pos.current().dueDate() != Item.NO_DATE) {
			cal.setTimeInMillis(pos.current().dueDate().getTimeMillis());
		}
		final Long originalDue = SyncEdit.dueOf(target);
		final DatePickerDialog.OnDateSetListener date = new DatePickerDialog.OnDateSetListener() {
			@Override
			public void onDateSet(DatePicker view, int year, int monthOfYear, int dayOfMonth) {
				cal.set(Calendar.YEAR, year);
				cal.set(Calendar.MONTH, monthOfYear);
				cal.set(Calendar.DAY_OF_MONTH, dayOfMonth);
				setItemDueDate(target, originalDue, cal.getTimeInMillis());
				if (pos.current() == target) set_due_date(d);
			}
		};
		d.setOnClickListener(new OnClickListener() {
			@Override
			public void onClick(View v) {
				DatePickerDialog dia = new DatePickerDialog(MainActivity.this, date, cal.get(Calendar.YEAR),
						cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH));
				dia.getDatePicker().setSpinnersShown(false);
				dia.getDatePicker().setCalendarViewShown(true);
				dia.show();
			}
		});
		if (pos.current().numKids() > 0) {
			DateAnalysis r = pos.analyzeDates();
			if (r.first_k != null) {
				LinearLayout h2 = new LinearLayout(this), h3 = new LinearLayout(this);
				TextView t2 = new TextView(this);
				t2.setText("First due: " + r.first_k.name() + ", ");
				TextView ds1 = new TextView(this);
				ds1.setText(r.first.toString());
				add(h2, t2, ds1);
				add(result, h2);
				ItemDate now = AndroidDateFactory.now();
				if (r.first.isBefore(now))
					ds1.setTextColor(Color.RED);
				if (pos.current().dueDate() != null && r.first.isAfter(pos.current().dueDate()))
					ds1.setTextColor(Color.RED);

				if (pos.current().dueDate() != null && r.first_k != r.last_k) {
					TextView t3 = new TextView(this);
					t3.setText("Last due: " + r.last_k.name() + ", ");
					TextView ds3 = new TextView(this);
					ds3.setText(r.last.toString());
					add(h3, t3, ds3);
					add(result, h3);
					if (r.last.isAfter(pos.current().dueDate()))
						ds3.setTextColor(Color.RED);
				}
			}
		}
		clear_date.setOnClickListener(new OnClickListener() {
			@Override
			public void onClick(View v) {
				setItemDueDate(target, SyncEdit.dueOf(target), null);
				if (pos.current() == target) set_due_date(d);
			}
		});
		return result;
	}

	/** Initialize grid to contain a view of all the checked items */
	private void setup_item_rows() {
		grid = new GridLayout(this);
		final Item current = pos.current();
		int i = 0;

		rows = pos.outline();
		for (Position.OutlineRow r : rows) {
			ViewGroup h = new LinearLayout(this);
			rowPanes.add(h);
			if (!itemPanes.containsKey(r.item)) itemPanes.put(r.item, h);
			grid.addView(h, nameCell(i));
			setup_row(i);
			i++;
		}
		if (sharedDraftParent == current) setupSharedDraftRow(i);
	}

	protected void newKid(boolean one_shot) {
		finishEditing();
		if (isFolder(pos.current())) {
			warn(FOLDER_ONLY_SHARED);
			return;
		}
		if (shared(pos.current())) {
			Item parent = pos.current();
			withSession(() -> startSharedDraft(parent, one_shot));
			return;
		}
		Item it = pos.createKid();
		if (one_shot) it.setRemoveOnFulfill(true);
		pos.setCompleted(it, false, AndroidDateFactory.now());
		pos.startEditing(it);
		setup();
	}

	private void finishEditing() {
		finishEditing(pos.current());
	}

	private void finishEditing(Item viewedItem) {
		if (!shared(viewedItem)) viewedItem.setNote(notes.getText().toString());
		finishSharedDraft();
		if (pos.isEditing()) {
			Item edited = pos.editItem();
			pos.finishEditing(edit_text.getText().toString());
			int row = childRow(edited);
			if (row >= 0) setup_row(row);
		}
	}

	/** Return the position in rows of the row of k, a child of the current item, or -1 if it has none. */
	private int childRow(Item k) {
		for (int i = 0; i < rows.size(); i++) {
			if (rows.get(i).item == k && rows.get(i).depth() == 0) return i;
		}
		return -1;
	}

	static ViewGroup add(ViewGroup p, View... n) {
		for (View v : n)
			p.addView(v);
		return p;
	}

	/**
	 * Draw row i of rows: indented by its depth, with its check box and name, or its name being
	 * edited, and the arrow that opens it.
	 */
	private void setup_row(final int i) {
		final Position.OutlineRow r = rows.get(i);
		final Item k = r.item;
		final ViewGroup row = rowPanes.get(i);
		boolean edited = pos.isEditing(k) && r.depth() == 0;
		Button down = null;
		row.removeAllViews();
		final android.widget.CheckBox cb;
		ViewGroup checkbox_area = new LinearLayout(this);
		checkbox_area.setMinimumWidth(180);
		// An item under another list in the outline is indented by its depth.
		checkbox_area.setPadding(Math.round(r.depth() * 28 * getResources().getDisplayMetrics().density), 0, 0, 0);
		row.addView(checkbox_area, fillWidth());

		if (pos.isCopying() && pos.copyBuffer().contains(k)) {
			row.setBackgroundColor(selectedColor);
		} else if (k == pos.found()) {
			row.setBackgroundColor(foundColor);
		}

		if (edited) {
			final TextView tf = new EditText(this);
			tf.setLines(1);
			tf.setText(k.name());
			tf.setInputType(InputType.TYPE_TEXT_FLAG_AUTO_CORRECT);
			
			edit_text = tf;
			add(checkbox_area, cb = new CheckBox(this));
			checkbox_area.addView(tf, fillWidth());

			tf.setOnKeyListener(new OnKeyListener() {
				@Override
				public boolean onKey(View v, int keyCode, KeyEvent event) {
					if (keyCode == KeyEvent.KEYCODE_ENTER) {
						pos.finishEditing(tf.getText().toString());
						setup_row(i);
					}
					return false;
				}
			});

		} else {
			cb = new CheckBox(this);
			// The box's label is the name, which showCompletion draws.
			cb.setTag(k);
			checkbox_area.addView(cb, fillWidth());
			if (r.repeated && k.numKids() > 0) {
				// An item whose items an earlier row shows says so instead of showing them again.
				TextView repeated = new TextView(this);
				repeated.setText("shown above");
				repeated.setTextColor(completedColor);
				repeated.setPadding(8, 0, 8, 0);
				repeated.setGravity(android.view.Gravity.CENTER_VERTICAL);
				checkbox_area.addView(repeated, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
						LinearLayout.LayoutParams.MATCH_PARENT));
			}
		}
		// A ticked box means the item is complete, as in the web app.
		cb.setChecked(r.last().isComplete());
		showCompletion(cb, k, rowName(r));

		ViewGroup buttons = new LinearLayout(this);

		grid.addView(buttons, gridCoord(i, 2));
		down = new Button(this);
		down.setText("►");
		if (k.hasIncompleteKids()) {
			down.setTextColor(ikArrowColor);
		}
		add(buttons, down);
		addHandlers(cb, down, r);
		rowOf.put(cb, i);
		rowOf.put(checkbox_area, i);
		rowOf.put(row, i);

		registerForContextMenu(checkbox_area);
		registerForContextMenu(cb);
		registerForContextMenu(row);
	}

	@Override
	public void onCreateContextMenu(ContextMenu c, View v, ContextMenuInfo inf) {
		Integer i = rowOf.get(v);
		if (i == null) return;
		Position.OutlineRow r = rows.get(i);
		if (r == context_row || isFolder(r.item))
			return; // avoid duplicating items; Shared is not edited, selected, or removed
		c.add("edit");
		c.add("select");
		c.add("remove");

		context_row = r;
	}

	/** The row whose context menu is open, or null. */
	Position.OutlineRow context_row;

	@Override
	public boolean onContextItemSelected(MenuItem item) {
		String op = item.getTitle().toString();
		Position.OutlineRow r = context_row;
		if (r == null) return true;
		if (op.equals("edit")) {
			editKid(r);
		} else if (op.equals("select")) {
			copyKid(r.item);
		} else if (op.equals("remove")) {
			removeKid(r);
		}
		return true;
	}

	/** Start editing the name of the item of row r: in place, in its own list, or through a shared edit. */
	private void editKid(Position.OutlineRow r) {
		finishEditing();
		Item k = r.item;
		if (shared(k)) {
			editSharedText(k, "name");
			return;
		}
		pos.moveDownAlong(r.route.subList(0, r.route.size() - 1));
		pos.startEditing(k);
		setup();
	}

	/** Remove the item of row r from the list it is shown in. */
	private void removeKid(Position.OutlineRow r) {
		removeItems(r.parent, Collections.singleton(r.item), r.route.subList(0, r.route.size() - 1));
	}

	/** Remove local links or ask before discarding visible children or queued edits. */
	private void removeLocalItems(Item parent, Collection<Item> children, List<Item> route, boolean confirmed) {
		Item at = pos.current();
		for (Item step : route) {
			if (!at.hasKid(step)) return;
			at = step;
		}
		if (at != parent) return;
		finishEditing();
		try {
			// Removing a list from Shared asks the server to forget it there, on every device.
			List<Id> lists = isFolder(parent) ? model.sharing().folderLists(children) : Collections.emptyList();
			pos.removeKidsAt(route, children, confirmed);
			if (!lists.isEmpty()) {
				model.sharing().noteRemovedFromFolder(lists);
				sharedDue = true;
			}
			if (!saveModel()) warn("Could not save the removal on this device.");
			scheduleAutomaticSync();
			setup();
		} catch (SharedRemovalWarning e) {
			new AlertDialog.Builder(this).setTitle("Remove shared list?")
					.setMessage(e.getMessage()).setNegativeButton(android.R.string.cancel, null)
					.setPositiveButton("Remove", (dialog, button) -> removeLocalItems(parent, children, route, true))
					.show();
		} catch (Warning w) {
			warn(w.getMessage());
		}
	}

	private void copyKid(Item k) {
		finishEditing();
		if (pos.copyBuffer().contains(k))
			pos.copyBuffer().remove(k);
		else
			pos.extendCopy(k);
		setup();
	}

	@Override
	public void onContextMenuClosed(Menu m) {
		context_row = null;
	}

	private void warn(String message) {
		AlertDialog.Builder builder = new AlertDialog.Builder(this);
		builder.setMessage(message).setTitle("Warning");

		AlertDialog d = builder.create();
		d.show();
	}

	private void addHandlers(final CheckBox cb, Button down, final Position.OutlineRow r) {
		final Item k = r.item;
		// The check box acts on the row's last item, which decides the row's completion.
		final Item last = r.last();

		cb.setOnClickListener(new OnClickListener() {
			@Override
			public void onClick(View v) {
				// Shared has no completion: tapping it opens it.
				if (last.hasIncompleteKids() || isFolder(k)) {
					navigateAlong(r.lastRoute());
					return;
				}
				Item viewedItem = pos.current();
				boolean completed = (shared(last) && last.removeWhenComplete() && last.isComplete()) || cb.isChecked();
				boolean removed = setItemCompleted(last, completed);
				// In an outline, completing an item can change the rows of its lists.
				if (removed || !pos.showCompleted() || pos.current().showsSubitems()) {
					finishEditing(viewedItem);
					setup();
				} else {
					showCompletion(cb, k, rowName(r));
				}
			}
		});
		down.setOnClickListener(new OnClickListener() {
			@Override
			public void onClick(View v) {
				navigateAlong(r.route);
			}
		});
	}
	
	/** The theme's ordinary text color for a check box, read from the first one shown. */
	private ColorStateList normalTextColor;

	/**
	 * Show the check box cb of a row whose first item is k, labeled name. A completed item is shown
	 * quietly, as the web app does: a gray box and gray, struck-out text. An incomplete item's box
	 * is in the arrows' cyan, so that what is left to do stands out, or red if the item or an
	 * incomplete descendant is past due.
	 */
	private void showCompletion(CheckBox cb, Item k, String name) {
		if (isFolder(k)) {
			// Shared, which shows the user's shared lists, has the share icon in place of a box.
			cb.setButtonDrawable(android.R.drawable.ic_menu_share);
			cb.setButtonTintList(ColorStateList.valueOf(ikArrowColor));
			cb.setChecked(false);
			SpannableStringBuilder label = new SpannableStringBuilder(k.name());
			label.setSpan(new StyleSpan(Typeface.BOLD), 0, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			cb.setText(label);
			cb.setContentDescription("Open " + k.name());
			return;
		}
		boolean complete = k.isComplete();
		if (normalTextColor == null) normalTextColor = cb.getTextColors();
		// A bold box, as in the web app, which the platform's thin one is not.
		int boxColor = complete ? completedColor : pos.isLate(k, AndroidDateFactory.now()) ? lateColor : ikArrowColor;
		cb.setButtonDrawable(new CheckBoxDrawable(boxColor,
				getResources().getDisplayMetrics().density));
		cb.setTextColor(complete ? ColorStateList.valueOf(completedColor) : normalTextColor);
		// A box whose name is being edited has no label.
		if (cb.getTag() != k) return;
		SpannableStringBuilder label = new SpannableStringBuilder(name);
		if (complete) label.setSpan(new StrikethroughSpan(), 0, label.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
		if (k.removeWhenComplete()) {
			// A one-shot item, removed when complete, has a small raised circled 1 after its name,
			// like the +1 that adds one, as in the web and iPhone apps. Only the name is struck out.
			label.append(' ');
			int start = label.length();
			label.append('\u2460');
			int end = label.length();
			label.setSpan(new SuperscriptSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			label.setSpan(new RelativeSizeSpan(0.8f), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			label.setSpan(new ForegroundColorSpan(completedColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
			cb.setContentDescription(name + ", removed when complete");
		} else {
			cb.setContentDescription(null);
		}
		cb.setText(label);
	}

	/** Return the text of row r: the names of its items, joined by " : ". */
	private static String rowName(Position.OutlineRow r) {
		StringBuilder name = new StringBuilder();
		for (Item item : r.items()) {
			if (name.length() > 0) name.append(" : ");
			name.append(item.name());
		}
		return name.toString();
	}

	/** Show the last item of route, whose items lead down from a child of the current item. */
	void navigateAlong(List<Item> route) {
		finishEditing();
		pos.moveDownAlong(route);
		setup();
		scheduleAutomaticSync();
	}

	LayoutParams gridCoord(int r, int c) {
		LayoutParams ret = new GridLayout.LayoutParams();
		ret.rowSpec = GridLayout.spec(r, 1);
		ret.columnSpec = GridLayout.spec(c, 1);
		return ret;
	}

	/**
	 * Return the layout of the name cell of row r: it takes the width the row's other cells leave,
	 * so that a long name wraps instead of pushing them off the screen.
	 */
	LayoutParams nameCell(int r) {
		LayoutParams ret = new GridLayout.LayoutParams();
		ret.rowSpec = GridLayout.spec(r, 1);
		ret.columnSpec = GridLayout.spec(0, 1, 1f);
		ret.width = 0;
		return ret;
	}

	/** Return the layout of a view that fills the rest of the width of a horizontal LinearLayout. */
	static LinearLayout.LayoutParams fillWidth() {
		return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
	}

	private View setup_top_line() {
		final Item current = pos.current();
		LinearLayout toprow = top_line;
		top_line.removeAllViews();
		TextView name = new TextView(this);
		if (!pos.current().isRoot()) {
			Button up = new Button(this);
			up.setText("▲");
			name.setText(pos.topline(current));
			add(toprow, up);
			up.setOnClickListener(new OnClickListener() {
				@Override
				public void onClick(View v) {
					navigateUp();
				}
			});
		}
	
		name.setPadding(5, 5, 5, 5);
		name.setTextSize(18);
		name.setTextColor(Color.WHITE);
		LinearLayout.LayoutParams expander = new LinearLayout.LayoutParams(1, LinearLayout.LayoutParams.MATCH_PARENT);
		expander.weight = 1.0f;
		name.setLayoutParams(expander);
		add(toprow, name);

		if (pos.copyBuffer().contains(current))
			name.setBackgroundColor(selectedColor);
		
		// Whether the list shows what is under its items, indented, as an outline, and whether it
		// shows its completed items: icons in the color of things to do when on.
		ImageButton subitems = toggleButton(ToggleIconDrawable.Kind.EXPAND, current.showsSubitems(),
				current.showsSubitems() ? "Collapse" : "Expand");
		add(toprow, subitems);
		subitems.setOnClickListener(view -> {
			finishEditing();
			keepingPlace(() -> {
				pos.toggleShowSubitems();
				setup();
			});
		});
		ImageButton completed = toggleButton(ToggleIconDrawable.Kind.COMPLETED, current.showComplete(),
				current.showComplete() ? "Hide completed" : "Show completed");
		add(toprow, completed);
		completed.setOnClickListener(view -> {
			finishEditing();
			keepingPlace(() -> {
				current.setShowComplete(!current.showComplete());
				setup();
			});
		});

		return toprow;
	}
	
	/**
	 * Run change, which changes which rows are shown and shows them again, and then scroll so that
	 * the row that was at the top of the screen is where it was. If that row is gone, as when its
	 * list collapses, the nearest list that held it takes its place.
	 */
	private void keepingPlace(Runnable change) {
		int scrollY = scroller.getScrollY();
		List<Item> anchor = null;
		int offset = 0;
		for (int i = 0; i < rows.size(); i++) {
			View pane = rowPanes.get(i);
			int top = grid.getTop() + pane.getTop();
			if (top + pane.getHeight() > scrollY) {
				anchor = rows.get(i).route;
				offset = top - scrollY;
				break;
			}
		}
		change.run();
		if (anchor == null) return;
		List<Item> wanted = anchor;
		int kept = offset;
		scroller.post(() -> {
			for (int length = wanted.size(); length > 0; length--) {
				List<Item> list = wanted.subList(0, length);
				for (int i = 0; i < rows.size(); i++) {
					if (rows.get(i).route.equals(list)) {
						scroller.scrollTo(0, grid.getTop() + rowPanes.get(i).getTop() - kept);
						return;
					}
				}
			}
		});
	}

	/** Return a button for the top row showing kind, in the color of things to do if on, labeled description. */
	private ImageButton toggleButton(ToggleIconDrawable.Kind kind, boolean on, String description) {
		ImageButton button = new ImageButton(this);
		button.setImageDrawable(new ToggleIconDrawable(kind, on ? ikArrowColor : completedColor,
				getResources().getDisplayMetrics().density));
		button.setContentDescription(description);
		button.setLayoutParams(new LinearLayout.LayoutParams(180, LinearLayout.LayoutParams.MATCH_PARENT));
		return button;
	}

	void navigateUp() {
		finishEditing();
		Item cur = pos.current();
		pos.moveUp();
		setup();
		scheduleAutomaticSync();
        scrollTo(cur);
	}
    private void scrollTo(Item cur) {
	    final ViewGroup v = itemPanes.get(cur);
        if (v != null) {
            scroller.post(new Runnable() {
                @Override
                public void run() {
                    scroller.scrollTo(0, v.getTop());
                }
            });
        }
    }

    void beep() {
        try {
            Uri notification = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            Ringtone r = RingtoneManager.getRingtone(getApplicationContext(), notification);
            r.play();
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    @Override
	public boolean onCreateOptionsMenu(Menu menu) {
		menu.add("Find…").setIcon(android.R.drawable.ic_menu_search).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
		menu.add("new");
		menu.add("hide/show completed");
		menu.add("sort by name").setCheckable(true);
		menu.add("sort by date").setCheckable(true);
		menu.add("select all");
		menu.add("import...");
		menu.add("export...");
		menu.add("Share list…");
		menu.add("Open shared list…");
		menu.add("Sync shared lists");
		menu.add("Account…");
		menu.add("Review shared edits…");
		menu.add("Disconnect from server…");
		return true;
	}

	/** Check the sort order of the open list. */
	@Override
	public boolean onPrepareOptionsMenu(Menu menu) {
		SortOrder order = pos.current().sortOrder();
		for (int i = 0; i < menu.size(); i++) {
			MenuItem item = menu.getItem(i);
			String op = item.getTitle().toString();
			if (op.equals("sort by name")) item.setChecked(order == SortOrder.ALPHABETIC);
			else if (op.equals("sort by date")) item.setChecked(order == SortOrder.DUE_DATE);
			else if (op.equals("Disconnect from server…")) item.setVisible(model.sharing().home() != null);
		}
		return super.onPrepareOptionsMenu(menu);
	}
	
	@Override
	public boolean onOptionsItemSelected(MenuItem item) {
		String op = item.getTitle().toString();
		if (op.equals("Find…")) {
			search();
			return true;
		} else if (op.equals("new")) {
			newKid(false);
		} else if (op.equals("hide/show completed")) {
			toggleShowCompleted();
		} else if (op.equals("sort by name")) {
			sort_by_name();
		} else if (op.equals("sort by date")) {
			sort_by_date();
		} else if (op.equals("select all")) {
			select_all();
		} else if (op.equals("import...")) {
			import_items();
		} else if (op.equals("export...")) {
			export_items();
		} else if (op.equals("Share list…")) {
			publishChecklist();
			return true;
		} else if (op.equals("Open shared list…")) {
			openSharedChecklist();
			return true;
		} else if (op.equals("Sync shared lists")) {
			syncShared(true);
			return true;
		} else if (op.equals("Account…")) {
			showAccount();
			return true;
		} else if (op.equals("Review shared edits…")) {
			reviewSharedEdits();
			return true;
		} else if (op.equals("Disconnect from server…")) {
			disconnectFromServer();
			return true;
		}
		return super.onOptionsItemSelected(item);
	}
	
	/// Start exporting the open checklist or a full backup from the root view.
	private void export_items() {
		finishEditing();
		if (Build.VERSION.SDK_INT < 19) {
			promptForFile(true);
			return;
		}

		try {
			pendingExport = File.createTempFile("multilist-", ".mlist", getCacheDir());
			Item item = pos.current();
			IO.exportToFile(item, new FileOutputStream(pendingExport));
			String title = item.isRoot() ? "multilist" : item.name().replace('/', '_').replace('\\', '_');
			Intent picker = new Intent(Intent.ACTION_CREATE_DOCUMENT)
					.addCategory(Intent.CATEGORY_OPENABLE)
					.setType("application/octet-stream")
					.putExtra(Intent.EXTRA_TITLE, title + ".mlist");
			startActivityForResult(picker, EXPORT_DOCUMENT);
		} catch (IOException | SecurityException | ActivityNotFoundException e) {
			clearPendingExport();
			warn("Could not export list. " + e.getMessage());
		}
	}

	/// Start selecting a checklist or backup to import.
	private void import_items() {
		if (shared(pos.current()) || isFolder(pos.current())) {
			warn("Open a private list to import a file.");
			return;
		}
		finishEditing();
		if (Build.VERSION.SDK_INT < 19) {
			promptForFile(false);
			return;
		}

		Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT)
				.addCategory(Intent.CATEGORY_OPENABLE)
				.setType("*/*");
		try {
			startActivityForResult(picker, IMPORT_DOCUMENT);
		} catch (ActivityNotFoundException e) {
			warn("This device could not open a file picker.");
		}
	}

	/// Finish importing or exporting the selected document.
	@Override
	protected void onActivityResult(int requestCode, int resultCode, Intent data) {
		super.onActivityResult(requestCode, resultCode, data);
		if (requestCode != IMPORT_DOCUMENT && requestCode != EXPORT_DOCUMENT) return;

		boolean exporting = requestCode == EXPORT_DOCUMENT;
		try {
			Uri document = data == null ? null : data.getData();
			if (resultCode != RESULT_OK || document == null) return;

			if (exporting) {
				if (pendingExport == null || !pendingExport.isFile()) {
					throw new IOException("Please choose Export again.");
				}
				OutputStream out = getContentResolver().openOutputStream(document);
				if (out == null) throw new IOException("Could not open the destination.");
				IO.copyFile(pendingExport, out);
			} else {
				InputStream in = getContentResolver().openInputStream(document);
				if (in == null) throw new IOException("Could not open the selected file.");
				applyImport(IO.importFromFile(in));
			}
		} catch (IOException | SecurityException e) {
			warn((exporting ? "Could not export list. " : "Could not import list. ")
					+ e.getMessage());
		} finally {
			if (exporting) clearPendingExport();
		}
	}

	/// Discard the export staged for the file picker.
	private void clearPendingExport() {
		if (pendingExport != null) {
			pendingExport.delete();
			pendingExport = null;
		}
	}

	/// Prompt for a file path on Android versions without the system document picker.
	private void promptForFile(final boolean exporting) {
		final EditText path = new EditText(this);
		path.setSingleLine(true);
		path.setHint("File path");
		new AlertDialog.Builder(this)
				.setTitle(exporting ? "Export list" : "Import list")
				.setView(path)
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton(exporting ? "Export" : "Import", (dialog, which) -> {
					String filename = path.getText().toString();
					try {
						if (filename.trim().isEmpty()) throw new IOException("Enter a file path.");
						if (exporting) {
							File destination = new File(filename);
							if (!destination.createNewFile()) throw new IOException("File already exists.");
							try {
								IO.exportToFile(pos.current(), new FileOutputStream(destination));
							} catch (IOException | SecurityException e) {
								destination.delete();
								throw e;
							}
						} else {
							applyImport(IO.importFromFile(new FileInputStream(filename)));
						}
					} catch (IOException | SecurityException e) {
						warn((exporting ? "Could not export list. " : "Could not import list. ")
								+ e.getMessage());
					}
				}).show();
	}

	/// Add an imported item or let the user choose how to apply a full backup.
	private void applyImport(final Object imported) {
		if (imported instanceof Model) {
			new AlertDialog.Builder(this)
					.setTitle("Import Multilist backup")
					.setMessage("Add the lists from this file to the list you have open.")
					.setNegativeButton(android.R.string.cancel, null)
					.setNeutralButton("Restore backup", (dialog, which) -> restoreBackup((Model) imported))
					.setPositiveButton("Add", (dialog, which) -> {
						pos.importChecklists((Model) imported);
						setup();
					}).show();
			return;
		}

		Item checklist = (Item) imported;
		if ("ALL".equals(checklist.name())) {
			// Older versions exported the root as an Item named ALL.
			new AlertDialog.Builder(this)
					.setTitle("Import legacy Multilist export")
					.setMessage("Restore the full collection or add it as a single list.")
					.setNegativeButton(android.R.string.cancel, null)
					.setNeutralButton("Add as list", (dialog, which) -> addImportedChecklist(checklist))
					.setPositiveButton("Restore backup", (dialog, which) -> restoreBackup(new Model(checklist)))
					.show();
		} else {
			addImportedChecklist(checklist);
		}
	}

	/// Add the imported checklist to the open list.
	private void addImportedChecklist(Item checklist) {
		pos.addKid(checklist);
		setup();
	}

	/// Ask before replacing the current model with a backup.
	private void restoreBackup(final Model backup) {
		new AlertDialog.Builder(this)
				.setTitle("Restore Multilist backup?")
				.setMessage("This will replace your current lists.")
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton("Restore", (dialog, which) -> {
					model = backup;
					pos = new Position(model);
					setup();
				}).show();
	}

	/** The text last searched for, offered again the next time. */
	private String lastSearch = "";

	/** Return a description of how many items on this device have names that contain text, and which of them is shown. */
	private String searchSummary(String text) {
		if (text.trim().isEmpty()) return "Type part of an item's name.";
		int count = pos.search(text).size();
		if (count == 0) return "No items match.";
		int shown = pos.foundIndex(text) + 1;
		if (count == 1) return shown > 0 ? "1 item matches. It is the one shown." : "1 item matches.";
		return shown > 0 ? count + " items match. Showing " + shown + " of " + count + "; Go shows the next."
				: count + " items match.";
	}

	/**
	 * Ask for part of an item's name, showing how many items match as it is typed, and then show
	 * the list of the next match, or select all the matches.
	 */
	private void search() {
		finishEditing();
		EditText text = sharingField("Name contains", InputType.TYPE_CLASS_TEXT);
		text.setText(lastSearch);
		text.setSelection(lastSearch.length());
		AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Find items").setMessage(searchSummary(lastSearch))
				.setView(text).setNegativeButton(android.R.string.cancel, null)
				.setNeutralButton("Select", (shown, button) -> showMatches(text.getText().toString(), false))
				.setPositiveButton("Go", (shown, button) -> showMatches(text.getText().toString(), true))
				.create();
		text.addTextChangedListener(new android.text.TextWatcher() {
			@Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
			@Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
			@Override public void afterTextChanged(android.text.Editable s) {
				dialog.setMessage(searchSummary(s.toString()));
			}
		});
		text.setOnEditorActionListener((view, action, event) -> {
			dialog.dismiss();
			showMatches(text.getText().toString(), true);
			return true;
		});
		dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
		dialog.show();
	}

	/**
	 * Show the list of the next item whose name contains text, as Position.nextMatch chooses it,
	 * if go, and otherwise select all such items.
	 */
	private void showMatches(String text, boolean go) {
		lastSearch = text;
		java.util.List<Item> matches = pos.search(text);
		if (matches.isEmpty()) {
			warn("No item's name contains \"" + text.trim() + "\".");
			return;
		}
		if (go) {
			Item next = pos.nextMatch(text);
			pos.showFound(next);
			setup();
			scheduleAutomaticSync();
			scrollTo(next);
		} else {
			pos.select(matches);
			setup();
		}
	}

	private void select_all() {
		finishEditing();
		for (Item k : pos.current())
			if (!k.isAnnotation()) pos.extendCopy(k);
		setup();
	}

	/**
	 * Return a view of annotation, an annotation of the current item, for under its note: its name,
	 * and its note if it has one, in the color of annotations. Tapping it opens the annotation.
	 */
	private View annotationView(Item annotation) {
		TextView view = new TextView(this);
		SpannableStringBuilder text = new SpannableStringBuilder(annotation.name());
		if (!annotation.note().isEmpty()) {
			int start = text.length();
			text.append('\n').append(annotation.note());
			text.setSpan(new RelativeSizeSpan(0.85f), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
		}
		view.setText(text);
		view.setTextColor(annotationColor);
		view.setTextSize(16);
		int padding = Math.round(8 * getResources().getDisplayMetrics().density);
		view.setPadding(padding, padding / 2, padding, padding / 2);
		view.setContentDescription("Annotation: " + annotation.name());
		view.setOnClickListener(v -> navigateAlong(Collections.singletonList(annotation)));
		return view;
	}

	private void sort_by_date() {
		sortBy(SortOrder.DUE_DATE);
	}

	private void sort_by_name() {
		sortBy(SortOrder.ALPHABETIC);
	}

	/** Show the open list sorted by [order] on this device, or in the order added if it already is. */
	private void sortBy(SortOrder order) {
		finishEditing();
		pos.setSortOrder(pos.current().sortOrder() == order ? null : order);
		setup();
	}

	private void toggleShowCompleted() {
		finishEditing();
		pos.toggleShowCompleted();
		setup();
	}
}
