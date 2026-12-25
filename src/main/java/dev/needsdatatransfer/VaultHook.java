package dev.needsdatatransfer;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.RegisteredServiceProvider;

/** Only load this class when the Vault plugin is enabled. */
final class VaultHook {

    private VaultHook() {
    }

    static void copyBalance(PlayerRef source, PlayerRef target, CopyReport report, StringBuilder oldValues) {
        RegisteredServiceProvider<Economy> provider = Bukkit.getServicesManager().getRegistration(Economy.class);
        if (provider == null) {
            report.warn("Vault is installed but no economy plugin is registered.");
            return;
        }
        Economy economy = provider.getProvider();
        OfflinePlayer from = Bukkit.getOfflinePlayer(source.uuid());
        OfflinePlayer to = Bukkit.getOfflinePlayer(target.uuid());

        if (!economy.hasAccount(from)) {
            report.warn("Source has no economy account, balance not changed.");
            return;
        }
        if (!economy.hasAccount(to) && !economy.createPlayerAccount(to)) {
            report.warn("Could not create an economy account for the target.");
            return;
        }

        double wanted = economy.getBalance(from);
        double current = economy.getBalance(to);
        oldValues.append("Balance before Vault sync = ").append(current).append(System.lineSeparator());

        double difference = wanted - current;
        if (Math.abs(difference) >= 0.000001) {
            EconomyResponse response = difference > 0
                    ? economy.depositPlayer(to, difference)
                    : economy.withdrawPlayer(to, -difference);
            if (!response.transactionSuccess()) {
                report.warn("Economy refused the balance change: " + response.errorMessage);
                return;
            }
        }
        report.done("Money (" + economy.format(wanted) + ", " + economy.getName() + ")");
    }
}
