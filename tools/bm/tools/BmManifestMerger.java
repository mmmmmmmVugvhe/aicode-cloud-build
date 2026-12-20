import com.android.manifmerger.ManifestMerger2;
import com.android.manifmerger.ManifestSystemProperty;
import com.android.manifmerger.MergingReport;
import com.android.utils.ILogger;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public final class BmManifestMerger {
    private static final ILogger LOGGER = new ILogger() {
        public void error(Throwable error, String message, Object... args) {
            System.err.println(String.format(message, args));
            if (error != null) error.printStackTrace(System.err);
        }
        public void warning(String message, Object... args) {
            System.err.println(String.format(message, args));
        }
        public void info(String message, Object... args) {}
        public void verbose(String message, Object... args) {}
    };

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Expected merge properties file");
        Properties properties = new Properties();
        try (InputStream stream = Files.newInputStream(Path.of(args[0]))) {
            properties.load(stream);
        }
        ManifestMerger2.Invoker merger = ManifestMerger2.newMerger(
            new File(required(properties, "main")), LOGGER, ManifestMerger2.MergeType.APPLICATION)
            .setNamespace(required(properties, "namespace"))
            .withFeatures(ManifestMerger2.Invoker.Feature.EXTRACT_FQCNS,
                          ManifestMerger2.Invoker.Feature.REMOVE_TOOLS_DECLARATIONS);
        merger.setPlaceHolderValue("buildType", required(properties, "buildType"));
        merger.setPlaceHolderValue("flavor", required(properties, "flavor"));
        merger.setOverride(ManifestSystemProperty.valueOf("PACKAGE"), required(properties, "applicationId"));
        merger.setOverride(ManifestSystemProperty.valueOf("VERSION_CODE"), required(properties, "versionCode"));
        merger.setOverride(ManifestSystemProperty.valueOf("VERSION_NAME"), required(properties, "versionName"));
        merger.setOverride(ManifestSystemProperty.valueOf("MIN_SDK_VERSION"), required(properties, "minSdk"));
        merger.setOverride(ManifestSystemProperty.valueOf("TARGET_SDK_VERSION"), required(properties, "targetSdk"));
        for (int index = 0; properties.containsKey("library." + index); index++) {
            merger.addLibraryManifest(new File(properties.getProperty("library." + index)));
        }
        for (int index = 0; properties.containsKey("overlay." + index); index++) {
            merger.addFlavorAndBuildTypeManifest(new File(properties.getProperty("overlay." + index)));
        }
        MergingReport report = merger.merge();
        Files.writeString(Path.of(required(properties, "report")), report.getReportString(), StandardCharsets.UTF_8);
        if (report.getResult().isError()) throw new IllegalStateException(report.getReportString());
        String document = report.getMergedDocument(MergingReport.MergedManifestKind.MERGED);
        if (document == null) throw new IllegalStateException("Manifest merger returned no document");
        Files.writeString(Path.of(required(properties, "output")), document, StandardCharsets.UTF_8);
    }

    private static String required(Properties properties, String key) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing property: " + key);
        return value;
    }
}
