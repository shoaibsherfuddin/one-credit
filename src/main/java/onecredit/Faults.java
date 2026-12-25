package onecredit;

/** Places where the tests and demos can make things go wrong. */
@FunctionalInterface
interface Faults {
    enum Point { BEFORE_COMMIT, AFTER_COMMIT }

    Faults NONE = (point, key) -> {};

    void at(Point point, String key);

    /** Whether to close the connection instead of replying. */
    default boolean loseReply(String key) {
        return false;
    }

    /** Stops the whole process on the spot, without running any cleanup. */
    static Faults crash(Point where, String when, int exitCode) {
        return (point, key) -> {
            if (point == where && key.equals(when)) Runtime.getRuntime().halt(exitCode);
        };
    }
}
