package dev.mark.utvremote;

import java.io.File;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;

/** FileProvider expects Android's slash-delimited canonical paths. */
@Implements(className = "androidx.core.content.FileProvider$SimplePathStrategy", isInAndroidSdk = false)
public class PortableFileProviderPaths {
    @RealObject private Object strategy;

    @Implementation
    protected boolean belongsToRoot(String path, String root) {
        if (File.separatorChar == '\\') return path.startsWith(root + File.separator);
        return Shadow.directlyOn(strategy, strategy.getClass().getName(), "belongsToRoot",
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String.class, path),
                org.robolectric.util.ReflectionHelpers.ClassParameter.from(String.class, root));
    }
}
