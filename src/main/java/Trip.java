// One settled trip from a log line. Every kind of trip Odo settles is a record listed in
// "permits", and nothing else can implement Trip.
//
// Adding a kind (for example DELIVERY) is deliberately loud:
//   1. Add a record here and list it in "permits".
//   2. The compiler now rejects every switch over Trip that does not handle it, because those
//      switches have no default branch. Each one is a place with a settlement rule to decide
//      (see BatchTally.settle). None of them can be forgotten.
//   3. Add its code to parse(). If you forget, TripModelTest fails, and in production a line
//      of that type stops the run with "unknown trip type" instead of being skipped.
sealed interface Trip permits Trip.Standard, Trip.Pool {

    String driver();
    String tripId();
    long fare();          // pesewas

    // The type code used for this kind of trip in the log files.
    String typeCode();

    record Standard(String driver, String tripId, long fare) implements Trip {
        public String typeCode() { return "STANDARD"; }
    }

    record Pool(String driver, String tripId, long fare) implements Trip {
        public String typeCode() { return "POOL"; }
    }

    // Turns the type code from a log line into a trip. An unknown code is an error: the
    // original code skipped such lines silently, which is how a new trip type once went
    // unpaid for a week.
    static Trip of(String typeCode, String driver, String tripId, long fare) {
        return switch (typeCode) {
            case "STANDARD" -> new Standard(driver, tripId, fare);
            case "POOL" -> new Pool(driver, tripId, fare);
            default -> throw new IllegalArgumentException("unknown trip type \"" + typeCode + "\"");
        };
    }
}
