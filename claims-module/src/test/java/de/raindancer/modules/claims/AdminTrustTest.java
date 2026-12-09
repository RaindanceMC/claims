package de.raindancer.modules.claims;

import de.raindancer.core.platform.command.PlayerTargets;
import de.raindancer.modules.claims.command.ClaimAdminCommand;
import de.raindancer.modules.claims.model.Claim;
import de.raindancer.modules.claims.model.ClaimNames;
import de.raindancer.modules.claims.model.ClaimPoint;
import de.raindancer.modules.claims.model.ClaimShape;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.bukkit.Server;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code /claimadmin trust|untrust <owner/claim> <player>}: trusting somebody in a claim without standing in it,
 * from the console too. {@code /claim trust} only knows the claim under the typer's feet, so an owner who is not
 * online could not have anybody trusted at all.
 */
class AdminTrustTest {

    private final Server server = mock(Server.class);
    private final ClaimServices claims = mock(ClaimServices.class, Answers.RETURNS_DEEP_STUBS);
    private final ConsoleCommandSender console = mock(ConsoleCommandSender.class);
    private final UUID owner = UUID.nameUUIDFromBytes("Raindancer118".getBytes());
    private Player friend;
    private Claim home;

    @BeforeEach
    void setUp() {
        PlayerTargets.useNicknames(null);
        when(console.getName()).thenReturn("CONSOLE");
        when(console.hasPermission(anyString())).thenReturn(true);
        friend = player("We21x");
        doReturn(List.of(friend)).when(server).getOnlinePlayers();
        when(claims.server()).thenReturn(server);
        when(claims.core().vanish().canSee(any(), any())).thenReturn(true);

        ClaimShape shape = new ClaimShape(List.of(
                new ClaimPoint(0, 0), new ClaimPoint(0, 16),
                new ClaimPoint(16, 16), new ClaimPoint(16, 0)), 0, 128);
        home = new Claim(UUID.randomUUID(), "rainshome", UUID.randomUUID(), "world", shape, owner);
        when(claims.names().resolve(eq("Raindancer118/rainshome"), any()))
                .thenReturn(new ClaimNames.Resolution(Optional.of(home), List.of()));
        when(claims.names().resolve(eq("nobody/nothing"), any()))
                .thenReturn(new ClaimNames.Resolution(Optional.empty(), List.of()));
        when(claims.names().qualified(home)).thenReturn("Raindancer118/rainshome");
        when(claims.names().primaryOwner(home)).thenReturn("Raindancer118");
    }

    private Player player(String name) {
        Player player = mock(Player.class);
        UUID id = UUID.nameUUIDFromBytes(name.getBytes());
        when(player.getName()).thenReturn(name);
        when(player.isOnline()).thenReturn(true);
        when(player.getUniqueId()).thenReturn(id);
        when(player.getServer()).thenReturn(server);
        when(server.getPlayerExact(name)).thenReturn(player);
        when(server.getPlayer(id)).thenReturn(player);
        return player;
    }

    private CommandSourceStack from(org.bukkit.command.CommandSender sender) {
        CommandSourceStack source = mock(CommandSourceStack.class);
        when(source.getSender()).thenReturn(sender);
        return source;
    }

    private void run(String... args) {
        new ClaimAdminCommand(() -> claims).execute(from(console), args);
    }

    @Test
    @DisplayName("the console trusts somebody in a named claim, saves it, and both sides are told")
    void consoleTrusts() {
        run("trust", "Raindancer118/rainshome", "We21x");

        assertThat(home.member(friend.getUniqueId()))
                .as("trusted the same way /claim trust does it")
                .hasValueSatisfying(member -> assertThat(member.has(
                        de.raindancer.core.world.protection.LandAction.BUILD)).isTrue());
        verify(claims.claimService()).saveAsync(home);
        verify(claims.messages()).send(console, "claim.trusted", "player", "We21x", "claim", "rainshome");
        // Told in the owner's name: the admin acted for them, and "CONSOLE trusted you" reads like a bug.
        verify(claims.messages()).send(friend, "notify.trusted",
                "player", "Raindancer118", "claim", "rainshome");
    }

    @Test
    @DisplayName("untrust takes it away again")
    void consoleUntrusts() {
        home.memberOrCreate(friend.getUniqueId()).applyDefaultTrust();

        run("untrust", "Raindancer118/rainshome", "We21x");

        assertThat(home.member(friend.getUniqueId())).isEmpty();
        verify(claims.claimService()).saveAsync(home);
    }

    @Test
    @DisplayName("an owner is not made a member of their own claim")
    void ownerIsRefused() {
        Player tom = player("Raindancer118");

        run("trust", "Raindancer118/rainshome", "Raindancer118");

        assertThat(home.member(tom.getUniqueId())).isEmpty();
        verify(claims.claimService(), never()).saveAsync(any());
    }

    @Test
    @DisplayName("an unknown claim is named back, and nothing is saved")
    void unknownClaim() {
        run("trust", "nobody/nothing", "We21x");

        verify(claims.messages()).send(console, "error.no-such-claim", "claim", "nobody/nothing");
        verify(claims.claimService(), never()).saveAsync(any());
    }

    @Test
    @DisplayName("missing words get the usage line")
    void usage() {
        run("trust", "Raindancer118/rainshome");

        verify(claims.messages()).send(console, "claim.who",
                "usage", "/claimadmin trust <owner/claim> <player>");
    }

    @Test
    @DisplayName("tab completion offers the word, the claim and then the player")
    void completes() {
        when(claims.names().suggestions(null)).thenReturn(List.of("Raindancer118/rainshome"));
        ClaimAdminCommand command = new ClaimAdminCommand(() -> claims);

        assertThat(command.suggest(from(console), new String[]{"tr"})).contains("trust", "transfer");
        assertThat(command.suggest(from(console), new String[]{"un"})).contains("untrust");
        assertThat(command.suggest(from(console), new String[]{"trust", "Rain"}))
                .containsExactly("Raindancer118/rainshome");
        assertThat(command.suggest(from(console), new String[]{"trust", "Raindancer118/rainshome", "We"}))
                .containsExactly("We21x");
    }
}
