// SPDX-License-Identifier: GPL-3.0-only
package dev.samy.downloads;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.UriPermission;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.AtomicFile;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.kerneldroid.karchiver.R;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import static dev.samy.downloads.Bits.need;
import static dev.samy.downloads.DownloadUiSession.Action;
import static dev.samy.downloads.DownloadUiSession.State;
import static dev.samy.downloads.DownloadUiSession.Work;

/** Private opt-in lab. Never processes content delivered by inbound intents. */
public final class DownloadsActivity extends Activity {
    private static final int RW = Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    private static final int SRC = 31;
    private static final int DIR = 32;
    private static final String PICKER_STATE = "bridge.picker";
    private static final String EXT = "com.android.externalstorage.documents";
    private static final String DOWN = "com.android.providers.downloads.documents";

    @SuppressLint("StaticFieldLeak") // Stores only Application context via getApplicationContext().
    private static BridgeRuntime runtime;
    private final EnumMap<Action, Button> buttons = new EnumMap<>(Action.class);
    private final Consumer<State> observer = this::render;
    private BridgeRuntime bridge;
    private TextView title, status, progressText, log;
    private LinearLayout progress;
    private AlertDialog confirmation;
    private int pendingPicker;

    private static synchronized BridgeRuntime getRuntime(Context context) {
        if (runtime == null) runtime = new BridgeRuntime(context.getApplicationContext());
        return runtime;
    }

    @Override protected void onCreate(Bundle previous) {
        super.onCreate(previous);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            finish();
            return;
        }
        bridge = getRuntime(this);
        if (previous != null) pendingPicker = previous.getInt(PICKER_STATE);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setClipToPadding(false);
        if (Build.VERSION.SDK_INT >= 35) {
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(20), dp(24), dp(32));
        scroll.addView(content);
        setContentView(scroll);

        title = new TextView(this);
        title.setTextSize(22);
        title.setAccessibilityHeading(true);
        content.addView(title);
        TextView intro = new TextView(this);
        intro.setText(R.string.bridge_screen_intro);
        intro.setPadding(0, dp(8), 0, dp(8));
        content.addView(intro);
        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, dp(8), 0, dp(8));
        content.addView(status);

        progress = new LinearLayout(this);
        progress.setOrientation(LinearLayout.HORIZONTAL);
        progress.setGravity(android.view.Gravity.CENTER_VERTICAL);
        ProgressBar spinner = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        progress.addView(spinner);
        progressText = new TextView(this);
        progressText.setPadding(dp(8), dp(10), 0, dp(10));
        progressText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        progress.addView(progressText);
        content.addView(progress);

        make(content, Action.SOURCE, R.string.bridge_screen_pick_zip, () -> pick(Action.SOURCE, SRC));
        make(content, Action.FOLDER, R.string.bridge_screen_pick_folder, () -> pick(Action.FOLDER, DIR));
        make(content, Action.EXTRACT, R.string.bridge_screen_extract, () -> {
            if (!can(Action.EXTRACT)) return;
            Local job = bridge.job;
            bridge.ui.submit(Work.EXTRACT, job::publish);
        });
        make(content, Action.SHRINK, R.string.bridge_screen_shrink, () -> confirm(Action.SHRINK));
        make(content, Action.RESUME, R.string.bridge_screen_resume, () -> confirm(Action.RESUME));
        make(content, Action.CLOSE, R.string.bridge_screen_close, () -> confirm(Action.CLOSE));
        make(content, Action.RETRY, R.string.bridge_screen_retry, () -> {
            if (can(Action.RETRY)) bridge.ui.refresh();
        });
        log = new TextView(this);
        log.setTextIsSelectable(true);
        log.setPadding(0, dp(8), 0, 0);
        content.addView(log);
        render(bridge.ui.state());
    }

    @Override protected void onStart() {
        super.onStart();
        if (bridge == null) return;
        bridge.ui.observe(observer);
        if (pendingPicker == 0 && !bridge.ui.state().isReadable()) bridge.ui.refresh();
    }

    @Override protected void onStop() {
        if (bridge != null) bridge.ui.removeObserver(observer);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (confirmation != null) confirmation.dismiss();
        super.onStop();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putInt(PICKER_STATE, pendingPicker);
        super.onSaveInstanceState(out);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void make(LinearLayout content, Action action, int label, Runnable callback) {
        Button button = new Button(this);
        buttons.put(action, button);
        button.setAllCaps(false);
        button.setText(label);
        button.setOnClickListener(ignored -> callback.run());
        content.addView(button);
    }

    private boolean can(Action action) {
        return pendingPicker == 0 && confirmation == null && bridge.ui.state().allows(action);
    }

    private String archiveLabel(Properties checkpoint) {
        String value = checkpoint.getProperty("src");
        if (value != null) {
            try {
                String id = DocumentsContract.getDocumentId(Uri.parse(value));
                return id.substring(id.lastIndexOf('/') + 1);
            } catch (IllegalArgumentException ignored) {
                // A malformed checkpoint must not crash the status screen.
            }
        }
        return getString(R.string.low_space_zip_title);
    }

    private void render(State view) {
        Properties checkpoint = view.checkpoint();
        String phase = checkpoint.getProperty("phase", "");
        title.setText(archiveLabel(checkpoint));
        int next;
        if (!view.isReadable()) {
            next = view.working == null ? R.string.bridge_screen_unreadable : R.string.bridge_screen_loading;
        } else {
            switch (phase) {
                case "FILE": next = R.string.bridge_screen_phase_file; break;
                case "NEXT": next = R.string.bridge_screen_phase_next; break;
                case "OUTPUT": next = R.string.bridge_screen_phase_output; break;
                case "VERIFIED": next = R.string.bridge_screen_phase_verified; break;
                case "CUT_INTENT": next = R.string.bridge_screen_phase_cut; break;
                case "DONE": next = R.string.bridge_screen_phase_done; break;
                default: next = R.string.bridge_screen_phase_empty; break;
            }
        }
        String details = getString(next);
        if (checkpoint.containsKey("count")) {
            details = getString(R.string.bridge_screen_phase_count, details,
                    checkpoint.getProperty("count"), checkpoint.getProperty("total", "?"));
        }
        if (("OUTPUT".equals(phase) || "VERIFIED".equals(phase) || "CUT_INTENT".equals(phase))
                && checkpoint.containsKey("name")) {
            details = getString(R.string.bridge_screen_phase_output_name, details, checkpoint.getProperty("name"));
        }
        status.setText(details);

        if (view.working == null) {
            progress.setVisibility(View.GONE);
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            setBusyText(view.working);
            progress.setVisibility(View.VISIBLE);
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        buttons.forEach((action, button) -> {
            button.setVisibility(view.shows(action) ? View.VISIBLE : View.GONE);
            button.setEnabled(pendingPicker == 0 && view.allows(action));
        });

        StringBuilder lines = new StringBuilder();
        for (DownloadUiSession.Message line : view.messages) {
            if (lines.length() > 0) lines.append('\n');
            switch (line.level) {
                case STOPPED: lines.append(getString(R.string.bridge_screen_stopped, line.text)); break;
                case JOURNAL: lines.append(getString(R.string.bridge_screen_journal, line.text)); break;
                default: lines.append(line.text); break;
            }
        }
        String contents = lines.toString();
        if (!contents.contentEquals(log.getText())) log.setText(contents);
        log.setVisibility(lines.length() == 0 ? View.GONE : View.VISIBLE);
    }

    private void setBusyText(Work work) {
        switch (work) {
            case SOURCE: progressText.setText(R.string.bridge_screen_checking_zip); break;
            case FOLDER: progressText.setText(R.string.bridge_screen_checking_folder); break;
            case EXTRACT: progressText.setText(R.string.bridge_screen_extracting); break;
            case SHRINK: progressText.setText(R.string.bridge_screen_shrinking); break;
            case CLOSE: progressText.setText(R.string.bridge_screen_closing); break;
            default: progressText.setText(R.string.bridge_screen_loading); break;
        }
    }

    private void confirm(Action action) {
        if (!can(action)) return;
        Properties expected = bridge.ui.state().checkpoint();
        String message;
        int positive;
        if (action == Action.CLOSE) {
            message = getString(R.string.bridge_screen_forget_notice);
            positive = R.string.bridge_screen_close;
        } else {
            message = getString(action == Action.RESUME ? R.string.bridge_screen_resume_notice
                    : R.string.bridge_screen_cut_notice, archiveLabel(expected),
                    expected.getProperty("oldSize", "?"), expected.getProperty("newSize", "?"),
                    expected.getProperty("name", "?"));
            positive = action == Action.RESUME ? R.string.bridge_screen_resume : R.string.bridge_screen_shrink;
        }
        BridgeRuntime jobRuntime = bridge;
        confirmation = new AlertDialog.Builder(this)
                .setMessage(message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(positive, (dialog, which) -> {
                    if (action == Action.CLOSE) {
                        jobRuntime.ui.submit(Work.CLOSE, () -> jobRuntime.forget(expected));
                    } else {
                        jobRuntime.ui.submit(Work.SHRINK, () -> {
                            jobRuntime.job.unchanged(expected);
                            jobRuntime.job.cut();
                        });
                    }
                }).create();
        confirmation.setOnDismissListener(ignored -> confirmation = null);
        confirmation.show();
    }

    private void pick(Action action, int request) {
        if (!can(action)) return;
        Intent picker = new Intent(request == SRC ? Intent.ACTION_OPEN_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT_TREE);
        if (request == SRC) {
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.setType("application/zip");
            picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(EXT, "primary:Download"));
        } else {
            picker.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri(EXT, "primary:Documents"));
        }
        picker.addFlags(RW | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        ResolveInfo resolver = getPackageManager().resolveActivity(picker, PackageManager.MATCH_SYSTEM_ONLY);
        if (resolver == null || resolver.activityInfo == null) {
            bridge.ui.note(getString(R.string.bridge_screen_no_picker));
            return;
        }
        picker.setPackage(resolver.activityInfo.packageName);
        pendingPicker = request;
        render(bridge.ui.state());
        try {
            startActivityForResult(picker, request);
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            pendingPicker = 0;
            render(bridge.ui.state());
            bridge.ui.note(getString(R.string.bridge_screen_no_picker));
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (bridge == null || (request != SRC && request != DIR) || request != pendingPicker) return;
        pendingPicker = 0;
        if (result == RESULT_OK && data != null && data.getData() != null) {
            BridgeRuntime jobRuntime = bridge;
            Uri selected = data.getData();
            int flags = data.getFlags();
            if (!jobRuntime.ui.submit(request == SRC ? Work.SOURCE : Work.FOLDER,
                    () -> jobRuntime.acceptSelection(request, selected, flags))) {
                jobRuntime.ui.note(getString(R.string.bridge_screen_busy_pick));
            }
        }
        render(bridge.ui.state());
    }

    /** This worker and resolver live in the app process, not in a particular Activity. */
    private static final class BridgeRuntime {
        final DownloadUiSession ui;
        final Local job;
        final Context app;
        final PendingGrantReleases grants;

        BridgeRuntime(Context app) {
            this.app = app;
            Handler main = new Handler(Looper.getMainLooper());
            ui = new DownloadUiSession(Executors.newSingleThreadExecutor(command ->
                    new Thread(command, "bridge-downloads-worker")), main::post, this::load);
            job = new Local(app, ui::note);
            grants = new PendingGrantReleases(new GrantFile(job), this::releaseIfPresent);
        }

        Properties load() throws Exception {
            Properties checkpoint = job.load();
            try {
                grants.reconcile(checkpoint);
            } catch (Exception retryLater) {
                // Grant cleanup never hides a valid job or blocks a pending archive cut.
                ui.note(app.getString(R.string.bridge_screen_grant_cleanup));
            }
            return checkpoint;
        }

        void acceptSelection(int request, Uri uri, int flags) throws Exception {
            boolean tree = request == DIR;
            Properties current = job.load();
            need(tree ? "FILE".equals(current.getProperty("phase")) : current.isEmpty(),
                    "The job changed while Files was open");
            job.trustUri(uri, tree);
            grants.reconcile(current);
            ContentResolver resolver = job.cr();
            UriPermission existing = existingGrant(uri);
            if (existing != null) {
                need(existing.isReadPermission() && existing.isWritePermission(), "Existing read-only grant");
                if (tree) job.folder(uri.toString(), false); else job.select(uri.toString(), false);
                return;
            }
            int needed = RW | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
            need((flags & needed) == needed, "Picker did not grant persistent read/write access");
            // The marker precedes the Android grant. If killed while admission is still scanning
            // the ZIP, a later worker can release this exact URI after it reads the job journal.
            grants.beforeMutation(Collections.singletonList(uri.toString()));
            try {
                resolver.takePersistableUriPermission(uri, RW);
                if (tree) job.folder(uri.toString(), true); else job.select(uri.toString(), true);
            } catch (Exception failed) {
                try { grants.reconcile(job.load()); }
                catch (Exception cleanup) { failed.addSuppressed(cleanup); }
                throw failed;
            }
        }

        void forget(Properties expected) throws Exception {
            job.unchanged(expected);
            grants.reconcile(expected);
            List<String> owned = new ArrayList<>(2);
            for (String key : new String[]{"src", "dir"}) {
                if (expected.containsKey(key) && "true".equals(expected.getProperty(key + "Grant"))) {
                    owned.add(expected.getProperty(key));
                }
            }
            grants.beforeMutation(owned);
            job.forget(expected);
            ui.clearMessages();
            // The next load retries this if the process stops between forgetting and releasing.
            grants.reconcile(job.load());
        }

        private UriPermission existingGrant(Uri uri) {
            for (UriPermission grant : job.cr().getPersistedUriPermissions()) {
                if (uri.equals(grant.getUri())) return grant;
            }
            return null;
        }

        private void releaseIfPresent(String value) throws Exception {
            Uri uri = Uri.parse(value);
            UriPermission grant = existingGrant(uri);
            if (grant == null) return;
            job.trustUri(uri, DocumentsContract.isTreeUri(uri));
            int modes = 0;
            if (grant.isReadPermission()) modes |= Intent.FLAG_GRANT_READ_URI_PERMISSION;
            if (grant.isWritePermission()) modes |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            if (modes != 0) job.cr().releasePersistableUriPermission(uri, modes);
        }
    }

    /** An app-private, bounded marker; never contains archive bytes or a write command. */
    private static final class GrantFile implements PendingGrantReleases.Store {
        private static final int VERSION = 1;
        private static final int MAX_URI_CHARS = 4096;
        private final AtomicFile storage;
        private final Local job;

        GrantFile(Local job) {
            this.job = job;
            storage = new AtomicFile(new File(job.directory, "bridge-grants.pending"));
        }

        @Override public List<String> read() throws Exception {
            try (DataInputStream input = new DataInputStream(storage.openRead())) {
                need(input.readInt() == VERSION, "Unknown temporary document-access marker");
                int count = input.readUnsignedByte();
                need(count <= 2, "Unexpected number of temporary document grants");
                List<String> result = new ArrayList<>(count);
                for (int i = 0; i < count; i++) {
                    String uri = input.readUTF();
                    need(!uri.isEmpty() && uri.length() <= MAX_URI_CHARS && !result.contains(uri),
                            "Invalid temporary document grant");
                    result.add(uri);
                }
                need(input.read() == -1, "Trailing temporary document-access data");
                return result;
            } catch (FileNotFoundException missing) {
                if (Files.notExists(storage.getBaseFile().toPath())) return Collections.emptyList();
                throw missing;
            }
        }

        @Override public void replace(List<String> pending) throws Exception {
            need(pending.size() <= 2, "Unexpected number of temporary document grants");
            FileOutputStream raw = storage.startWrite();
            try {
                DataOutputStream out = new DataOutputStream(raw);
                out.writeInt(VERSION);
                out.writeByte(pending.size());
                for (String uri : pending) {
                    need(!uri.isEmpty() && uri.length() <= MAX_URI_CHARS, "Temporary document URI too long");
                    out.writeUTF(uri);
                }
                out.flush();
                raw.getFD().sync();
            } catch (Exception failed) {
                storage.failWrite(raw);
                throw failed;
            }
            storage.finishWrite(raw);
            need(read().equals(pending), "Could not save temporary document-access marker");
            job.syncDir();
        }
    }

    static final class Document extends DownloadJob.F {
        final ParcelFileDescriptor p;final FileDescriptor fd;
        Document(ParcelFileDescriptor p,StructStat s)throws Exception{
            super(s.st_dev+":"+s.st_ino,s.st_dev+":"+Os.fstatvfs(p.getFileDescriptor()).f_fsid);
            this.p=p;fd=p.getFileDescriptor();
            need(OsConstants.S_ISREG(s.st_mode)&&s.st_nlink==1&&s.st_ino>0&&s.st_dev!=0,"Unverified regular file");
            Os.lseek(fd,0,OsConstants.SEEK_CUR);
        }
        int size()throws Exception{long n=Os.fstat(fd).st_size;need(n>=0&&n<=ZipIndex.MAX_ZIP,"Unsupported length");return (int)n;}
        @Override public void read(int at,byte[] data,int n)throws Exception{
            int d=0;while(d<n){int x=Os.pread(fd,data,d,n-d,at+d);need(x>0,"Short read");d+=x;}
        }
        void write(int at,byte[] data,int offset,int n)throws Exception{
            int d=0;while(d<n){int x=Os.pwrite(fd,data,offset+d,n-d,at+d);need(x>0,"Short write");d+=x;}
        }
        void truncate(int n)throws Exception{Os.ftruncate(fd,n);}
        void sync()throws Exception{Os.fsync(fd);}
        @Override public void close()throws IOException{p.close();}
    }

    private static final class Local extends DownloadJob {
        private final Context app;
        private final Consumer<String> log;

        Local(Context app, Consumer<String> log) {
            super(app.getNoBackupFilesDir());
            this.app = app;
            this.log = log;
        }

        ContentResolver cr() { return app.getContentResolver(); }
        @Override void trust(String uri, boolean tree) throws Exception { trustUri(Uri.parse(uri), tree); }
        @Override void say(String line) { log.accept(line); }

        void trustUri(Uri u,boolean tree)throws Exception{
            String a=u.getAuthority();
            need("content".equals(u.getScheme())&&(EXT.equals(a)||!tree&&DOWN.equals(a)),"Not a stock local storage document");
            ProviderInfo p=app.getPackageManager().resolveContentProvider(a,0);
            need(p!=null&&(p.applicationInfo.flags&ApplicationInfo.FLAG_SYSTEM)!=0&&
                    app.getPackageManager().checkSignatures("android",p.packageName)==PackageManager.SIGNATURE_MATCH,"Unsigned local provider");
            need(DocumentsContract.isTreeUri(u)==tree,"Wrong document type");
            String id=tree?DocumentsContract.getTreeDocumentId(u):DocumentsContract.getDocumentId(u);
            if(tree)need(id.length()<512&&id.startsWith("primary:")&&!id.equals("primary:")&&!id.contains("..")&&!id.startsWith("primary:Android/")&&
                    u.equals(DocumentsContract.buildTreeDocumentUri(EXT,id)),"Choose a primary storage subfolder");
            else {
                String prefix=EXT.equals(a)?"primary:":"raw:/storage/emulated/0/";
                String rel=id.startsWith(prefix)?id.substring(prefix.length()):"";
                need(u.equals(DocumentsContract.buildDocumentUri(a,id))&&id.startsWith(prefix)&&
                    !rel.isEmpty()&&rel.length()<=512&&!rel.contains("..")&&!rel.contains("\\")&&
                    !rel.startsWith("Android/")&&rel.toLowerCase(Locale.ROOT).endsWith(".zip"),
                    "Choose a local ZIP on internal storage (outside Android/)");
            }
        }

        F open(String path,String mode)throws Exception{
            Uri u=Uri.parse(path);
            need(EXT.equals(u.getAuthority())||DOWN.equals(u.getAuthority()),"Unexpected provider");
            ParcelFileDescriptor p=cr().openFileDescriptor(u,mode);need(p!=null,"Document unavailable");
            try { return new Document(p, Os.fstat(p.getFileDescriptor())); }
            catch (Exception failed) {
                try { p.close(); } catch (IOException closeFailed) { failed.addSuppressed(closeFailed); }
                throw failed;
            }
        }
        String create(String path,String name)throws Exception{
            Uri tree=Uri.parse(path);String parent=DocumentsContract.getTreeDocumentId(tree);
            Uri folder=DocumentsContract.buildDocumentUriUsingTree(tree,parent);
            String mime=null;
            int dot=name.lastIndexOf('.');
            if(dot>0)mime=MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                name.substring(dot+1).toLowerCase(Locale.ROOT));
            Uri raw=DocumentsContract.createDocument(cr(),folder,mime==null?"application/octet-stream":mime,name);
            need(raw!=null&&EXT.equals(raw.getAuthority()),"Fresh output creation failed");
            String id=DocumentsContract.getDocumentId(raw);
            need(id.equals(parent+"/"+name),"Provider renamed output. No write.");
            return DocumentsContract.buildDocumentUriUsingTree(tree,id).toString();
        }
        void syncDir()throws Exception{
            FileDescriptor d=Os.open(directory.getAbsolutePath(),OsConstants.O_RDONLY|OsConstants.O_NOFOLLOW,0);
            try{need(OsConstants.S_ISDIR(Os.fstat(d).st_mode),"Private journal directory changed");Os.fsync(d);}
            finally{Os.close(d);}
        }
    }
}
