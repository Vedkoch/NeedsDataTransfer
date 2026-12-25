package dev.needsdatatransfer;

import java.util.ArrayList;
import java.util.List;

final class CopyReport {

    final List<String> done = new ArrayList<>();
    final List<String> warnings = new ArrayList<>();

    void done(String line) {
        done.add(line);
    }

    void warn(String line) {
        warnings.add(line);
    }
}
