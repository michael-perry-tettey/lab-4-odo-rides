import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;

// Locates the sample day on the test classpath (copied from data/ by the build), so tests do
// not depend on the directory they are run from.
final class TestData {

    private TestData() {}

    static Path sampleDay() {
        URL expected = TestData.class.getClassLoader().getResource("sample-data/EXPECTED.txt");
        if (expected == null) {
            throw new IllegalStateException("sample-data/EXPECTED.txt is not on the test classpath; build with Maven");
        }
        try {
            return Path.of(expected.toURI()).getParent();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }
}
