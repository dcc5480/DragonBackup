package io.github.dcc5480.dragonbackup.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionProviders;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** The rest of a command line as one argument, and its completions, for
 * Minecraft 26.4+, which refuses Brigadier's own: the game must be able to send them. See build.gradle. */
public final class ArgumentCompat {
    private ArgumentCompat() {
    }

    public static ArgumentType<String> restOfLine() {
        return StringArgument.greedyString();
    }

    public static SuggestionProvider<CommandSourceStack> suggestions(Function<SuggestionsBuilder, CompletableFuture<Suggestions>> suggest) {
        return SuggestionProviders.serverOnly((server, context, builder) -> suggest.apply(builder));
    }
}
