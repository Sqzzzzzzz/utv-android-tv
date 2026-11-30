package dev.mark.utvremote;

import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.util.ReflectionHelpers;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, qualifiers = "w960dp-h540dp-land-mdpi")
public final class SettingsHistoryTest {
    private static ResolveInfo handler(String pkg) {
        ResolveInfo info = new ResolveInfo(); info.activityInfo = new ActivityInfo();
        info.activityInfo.packageName = pkg; info.activityInfo.name = pkg + ".Picker"; return info;
    }
    private ShadowPackageManager packages() {
        return Shadows.shadowOf(RuntimeEnvironment.getApplication().getPackageManager());
    }
    private void register(String action, String type, String pkg) {
        packages().addResolveInfoForIntent(new Intent(action).addCategory(Intent.CATEGORY_OPENABLE).setType(type), handler(pkg));
    }

    @Test public void televisionDocumentStubIsNotTreatedAsAFilePicker() {
        String stub = "com.android.tv.frameworkpackagestubs";
        register(Intent.ACTION_OPEN_DOCUMENT, "*/*", stub);
        register(Intent.ACTION_GET_CONTENT, "application/json", stub);
        ActivityController<SettingsActivity> c = Robolectric.buildActivity(SettingsActivity.class).setup();
        try {
            ReflectionHelpers.callInstanceMethod(c.get(), "loadHistory");
            assertNull(Shadows.shadowOf(c.get()).getNextStartedActivity());
            TextView status = ReflectionHelpers.getField(c.get(), "status");
            assertTrue(status.getText().toString().contains("файловый менеджер"));
        } finally { c.pause().stop().destroy(); }
    }

    @Test public void installedFileManagerIsOfferedWhenTheSystemPickerIsMissing() {
        register(Intent.ACTION_OPEN_DOCUMENT, "*/*", "com.android.tv.frameworkpackagestubs");
        register(Intent.ACTION_GET_CONTENT, "application/json", "com.example.files");
        ActivityController<SettingsActivity> c = Robolectric.buildActivity(SettingsActivity.class).setup();
        try {
            ReflectionHelpers.callInstanceMethod(c.get(), "loadHistory");
            Intent started = Shadows.shadowOf(c.get()).getNextStartedActivity();
            assertNotNull(started);
            assertEquals(Intent.ACTION_CHOOSER, started.getAction());
            Intent target = started.getParcelableExtra(Intent.EXTRA_INTENT);
            assertEquals(Intent.ACTION_GET_CONTENT, target.getAction());
        } finally { c.pause().stop().destroy(); }
    }

    @Test public void realSystemPickerIsUsedDirectly() {
        register(Intent.ACTION_OPEN_DOCUMENT, "*/*", "com.android.documentsui");
        ActivityController<SettingsActivity> c = Robolectric.buildActivity(SettingsActivity.class).setup();
        try {
            ReflectionHelpers.callInstanceMethod(c.get(), "loadHistory");
            Intent started = Shadows.shadowOf(c.get()).getNextStartedActivity();
            assertNotNull(started); assertEquals(Intent.ACTION_OPEN_DOCUMENT, started.getAction());
        } finally { c.pause().stop().destroy(); }
    }
}
