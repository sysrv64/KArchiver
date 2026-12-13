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
    public static final String GRANT_READ = "read";
    public static final String GRANT_WRITE = "write";
    public static final String GRANT_TO_PACKAGE = "grant_to_package";
    public static final String REVOKE_FROM_PACKAGE = "revoke_from_package";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        Uri uri = Uri.parse(in.getStringExtra(EXTRA_URI));
        String grant = in.getStringExtra(EXTRA_GRANT);
        String targetPackage = in.getStringExtra(EXTRA_TARGET_PACKAGE);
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
            view.addFlags(flags | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(view);
        }
        finish();
    }
}
