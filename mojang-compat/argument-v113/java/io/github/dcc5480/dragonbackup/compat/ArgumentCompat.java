package io.github.dcc5480.dragonbackup.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.minecraft.commands.CommandSourceStack;

import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/** The rest of a command line as one argument, and its completions, before
 * Minecraft 26.4: Brigadier's own. See build.gradle. */
public final class ArgumentCompat {
    private ArgumentCompat() {
    }

    public static ArgumentType<String> restOfLine() {
        return StringArgumentType.greedyString();
    }

    public static SuggestionProvider<CommandSourceStack> suggestions(Function<SuggestionsBuilder, CompletableFuture<Suggestions>> suggest) {
        return (context, builder) -> suggest.apply(builder);
    }
}
