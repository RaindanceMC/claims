package de.raindancer.modules.claims.command;

import de.raindancer.modules.claims.ClaimServices;
import de.raindancer.modules.claims.model.Claim;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.UUID;

/** Trusting and untrusting, shared by {@code /claim trust} and {@code /claimadmin trust}. */
final class Trusting {

    private Trusting() {
    }

    /**
     * @param typed    the name as the sender typed it, for the replies
     * @param actingAs whose name the trusted player is told it came from
     */
    static void change(ClaimServices claims, CommandSender sender, Claim claim, UUID who, String typed,
                       boolean adding, String actingAs) {
        if (claim.isOwner(who)) {
            claims.messages().send(sender, "claim.already-an-owner", "player", typed);
            return;
        }
        if (adding) {
            claim.memberOrCreate(who).applyDefaultTrust();
            claims.messages().send(sender, "claim.trusted", "player", typed, "claim", claim.name());
            // Told if they are online to be told — otherwise the only way to find out is walking into
            // the claim and noticing the border no longer refuses you.
            Player theirs = claims.server().getPlayer(who);
            if (theirs != null) {
                claims.messages().send(theirs, "notify.trusted", "player", actingAs, "claim", claim.name());
            }
        } else if (claim.removeMember(who)) {
            claims.messages().send(sender, "claim.untrusted", "player", typed, "claim", claim.name());
        } else {
            claims.messages().send(sender, "claim.not-trusted", "player", typed);
            return;
        }
        claims.claimService().saveAsync(claim);
    }
}
