package dev.needsdatatransfer;

import org.bukkit.Bukkit;
import org.bukkit.scoreboard.Objective;
import org.bukkit.scoreboard.Score;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

final class ScoreboardCopier {

    private ScoreboardCopier() {
    }

    /** Main scoreboard only. Scores are stored by player name, not UUID. */
    static void copy(PlayerRef source, PlayerRef target, CopyReport report, StringBuilder oldValues) {
        Scoreboard board = Bukkit.getScoreboardManager().getMainScoreboard();
        int copied = 0;

        for (Objective objective : board.getObjectives()) {
            if (objective.getTrackedCriteria().isReadOnly()) {
                continue;
            }
            Score from = objective.getScore(source.name());
            Score to = objective.getScore(target.name());
            if (to.isScoreSet()) {
                oldValues.append("Old score ").append(objective.getName()).append(" = ")
                        .append(to.getScore()).append(System.lineSeparator());
            }
            if (from.isScoreSet()) {
                to.setScore(from.getScore());
                copied++;
            } else if (to.isScoreSet()) {
                to.resetScore();
            }
        }

        Team sourceTeam = board.getEntryTeam(source.name());
        Team targetTeam = board.getEntryTeam(target.name());
        if (targetTeam != null) {
            oldValues.append("Old team = ").append(targetTeam.getName()).append(System.lineSeparator());
            targetTeam.removeEntry(target.name());
        }
        if (sourceTeam != null) {
            sourceTeam.addEntry(target.name());
        }

        report.done("Scoreboard (" + copied + " scores" + (sourceTeam != null ? " and team" : "") + ")");
    }
}
