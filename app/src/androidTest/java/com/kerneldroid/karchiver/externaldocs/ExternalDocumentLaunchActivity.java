package com.kerneldroid.karchiver.externaldocs;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

public class ExternalDocumentLaunchActivity extends Activity {

    public static final String EXTRA_URI = "external_uri";
    public static final String EXTRA_MIME = "external_mime";
    public static final String EXTRA_ACTION = "external_action";
    public static final String EXTRA_GRANT = "external_grant";
    public static final String EXTRA_TARGET_PACKAGE = "external_target_package";
    public static final String EXTRA_TARGET_CLASS = "external_target_class";
    /** Extra launch flags; only FLAG_ACTIVITY_MULTIPLE_TASK and FLAG_ACTIVITY_NEW_DOCUMENT are honoured. */
    public static final String EXTRA_LAUNCH_FLAGS = "external_launch_flags";
    public static final String GRANT_READ = "read";
    public static final String GRANT_WRITE = "write";
    public static final String GRANT_TO_PACKAGE = "grant_to_package";
    public static final String REVOKE_FROM_PACKAGE = "revoke_from_package";

    /** Fixed activity targets in the app under test. */
    public static final String TEXT_ALIAS = "com.kerneldroid.karchiver.text.ui.ExternalTextOpenActivity";
    public static final String ARCHIVE_BROWSER = "com.kerneldroid.karchiver.MainActivity";

    /** The app under test: this test APK's package without its ".test" suffix. */
    private String appUnderTest() {
        String own = getPackageName();
        return own.endsWith(".test") ? own.substring(0, own.length() - ".test".length()) : null;
    }

    /** Only this fixture's own test provider and MediaStore items, never arbitrary providers. */
    private boolean isFixtureUri(Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme())) return false;
        String authority = uri.getAuthority();
        return (getPackageName() + ".externaldocs").equals(authority) || "media".equals(authority);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        String rawUri = in.getStringExtra(EXTRA_URI);
        Uri uri = rawUri == null ? null : Uri.parse(rawUri);
        String grant = in.getStringExtra(EXTRA_GRANT);
        String targetPackage = in.getStringExtra(EXTRA_TARGET_PACKAGE);
        String action = in.getStringExtra(EXTRA_ACTION);
        boolean viewAction = Intent.ACTION_VIEW.equals(action) || Intent.ACTION_EDIT.equals(action);
        String targetClass = in.getStringExtra(EXTRA_TARGET_CLASS);
        boolean archiveFixture = Intent.ACTION_VIEW.equals(action) && ARCHIVE_BROWSER.equals(targetClass)
                && "application/zip".equals(in.getStringExtra(EXTRA_MIME)) && GRANT_READ.equals(grant)
                && uri != null && uri.getPathSegments().size() == 1
                && ExternalDocumentTestProvider.ARCHIVE_PIPE.equals(uri.getPathSegments().get(0));
        if (!isFixtureUri(uri) ||
                targetPackage == null || !targetPackage.equals(appUnderTest()) ||
                (!REVOKE_FROM_PACKAGE.equals(action) && !(GRANT_READ.equals(grant) || GRANT_WRITE.equals(grant))) ||
                !(GRANT_TO_PACKAGE.equals(action) || REVOKE_FROM_PACKAGE.equals(action) || viewAction) ||
                (viewAction && !TEXT_ALIAS.equals(targetClass) && !archiveFixture)) {
            finish();
            return;
        }
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (GRANT_WRITE.equals(grant)) {
            flags |= Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        }
        if (GRANT_TO_PACKAGE.equals(in.getStringExtra(EXTRA_ACTION))) {
            grantUriPermission(targetPackage, uri, flags);
        } else if (REVOKE_FROM_PACKAGE.equals(in.getStringExtra(EXTRA_ACTION))) {
            revokeUriPermission(targetPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } else {
            Intent view = new Intent(in.getStringExtra(EXTRA_ACTION));
            view.setDataAndType(uri, in.getStringExtra(EXTRA_MIME));
            view.setClassName(targetPackage, in.getStringExtra(EXTRA_TARGET_CLASS));
            view.addFlags(flags | Intent.FLAG_ACTIVITY_NEW_TASK | in.getIntExtra(EXTRA_LAUNCH_FLAGS, 0)
                    & (Intent.FLAG_ACTIVITY_MULTIPLE_TASK | Intent.FLAG_ACTIVITY_NEW_DOCUMENT));
            startActivity(view);
        }
        finish();
    }
}
