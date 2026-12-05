import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

// Writes the deterministic sample day (seed 42) and its known correct answer, EXPECTED.txt.
// The expected figures are computed here independently of the settlement code, so the
// stress harness checks the job against a separate calculation, not against itself.
final class SampleDataGenerator {

    static final int FILES = 150;
    static final int RECORDS_PER_FILE = 60;
    static final int DRIVERS = 12;
    static final long SEED = 42;

    private SampleDataGenerator() {}

    static void generate(Path dataDir) throws IOException {
        Files.createDirectories(dataDir);
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dataDir, "*.log")) {
            for (Path p : ds) Files.delete(p);
        }
        Random rnd = new Random(SEED);
        long expectedGrand = 0;
        long expectedPoolFares = 0;
        Set<String> expectedPoolNotes = new HashSet<>();
        for (int i = 0; i < FILES; i++) {
            StringBuilder sb = new StringBuilder();
            int hour = i % 15 + 6;
            for (int j = 0; j < RECORDS_PER_FILE; j++) {
                String driver = String.format("DRIVER_%02d", rnd.nextInt(DRIVERS) + 1);
                String trip = String.format("T%03d-%02d", i + 1, j + 1);
                long fare = 1500 + rnd.nextInt(6000);
                if (rnd.nextInt(14) == 0) {
                    sb.append(driver).append(',').append(trip).append(",POOL,").append(fare).append('\n');
                    expectedGrand += fare * 70 / 100;
                    expectedPoolFares += fare;
                    expectedPoolNotes.add("Pool trip " + trip + " for " + driver + ": fare " + fare + ", driver share 70%");
                } else {
                    sb.append(driver).append(',').append(trip).append(",STANDARD,").append(fare).append('\n');
                    expectedGrand += fare * 80 / 100;
                }
            }
            Files.writeString(dataDir.resolve(String.format("trips_%03d_h%02d.log", i + 1, hour)), sb.toString());
        }
        Files.writeString(dataDir.resolve("EXPECTED.txt"),
                expectedGrand + "," + expectedPoolFares + "," + expectedPoolNotes.size() + "\n");
        System.out.println("Generated " + FILES + " files. Expected: grand total " + expectedGrand
                + ", pool fares " + expectedPoolFares + ", " + expectedPoolNotes.size() + " pool settlement notes.");
    }
}
