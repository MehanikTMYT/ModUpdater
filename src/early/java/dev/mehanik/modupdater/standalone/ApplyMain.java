package dev.mehanik.modupdater.standalone;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Standalone (JDK-only) step that runs after the game has exited: it waits for the game process, then
 * applies the staged plan. Loaded mod jars are held open by the game (and locked on Windows), so they can only be
 * swapped once that process is gone.
 * <p>
 * Plan format, one operation per line, tab separated: {@code DELETE <path>} or {@code MOVE <from> <to>}.
 * <p>
 * Usage: {@code java -cp applier.jar dev.mehanik.modupdater.standalone.ApplyMain <game-pid> <plan-file>}
 */
public final class ApplyMain
{
    private static final int ATTEMPTS = 40;
    private static final long RETRY_MILLIS = 500L;

    private ApplyMain()
    {
    }

    public static void main(final String[] args) throws Exception
    {
        if (args.length < 2)
        {
            System.err.println("Usage: ApplyMain <game-pid> <plan-file>");
            System.exit(2);
        }
        final long pid = Long.parseLong(args[0]);
        final Path plan = Path.of(args[1]);
        final Path log = plan.resolveSibling("apply.log");

        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(log, StandardCharsets.UTF_8,
            StandardOpenOption.CREATE, StandardOpenOption.APPEND)))
        {
            out.println("== " + LocalDateTime.now() + " waiting for process " + pid);
            out.flush();
            final Optional<ProcessHandle> game = ProcessHandle.of(pid);
            if (game.isPresent())
            {
                try
                {
                    game.get().onExit().get(10, TimeUnit.MINUTES);
                }
                catch (final Exception e)
                {
                    out.println("Game did not exit within 10 minutes, giving up; the plan stays for the next run.");
                    return;
                }
            }

            if (!Files.exists(plan))
            {
                out.println("No plan file, nothing to do.");
                return;
            }

            final List<String> lines = Files.readAllLines(plan, StandardCharsets.UTF_8);
            int failures = 0;
            for (final String line : lines)
            {
                if (line.isBlank())
                {
                    continue;
                }
                final String[] parts = line.split("\t");
                final boolean ok = switch (parts[0])
                {
                    case "DELETE" -> retry(() -> Files.deleteIfExists(Path.of(parts[1])), out, line);
                    case "MOVE" -> retry(() -> move(Path.of(parts[1]), Path.of(parts[2])), out, line);
                    default ->
                    {
                        out.println("Unknown operation: " + line);
                        yield false;
                    }
                };
                if (!ok)
                {
                    failures++;
                }
            }

            if (failures == 0)
            {
                Files.deleteIfExists(plan);
                out.println("Applied " + lines.size() + " operations.");
            }
            else
            {
                out.println(failures + " operations failed; the plan is kept and retried after the next exit.");
            }
        }
    }

    private static void move(final Path from, final Path to) throws IOException
    {
        if (!Files.exists(from))
        {
            // Already moved by an earlier, partially successful run.
            return;
        }
        Files.createDirectories(to.toAbsolutePath().getParent());
        try
        {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        }
        catch (final IOException atomicFailed)
        {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static boolean retry(final IoAction action, final PrintWriter out, final String what)
    {
        IOException last = null;
        for (int i = 0; i < ATTEMPTS; i++)
        {
            try
            {
                action.run();
                out.println("ok   " + what);
                return true;
            }
            catch (final IOException e)
            {
                // Windows keeps file handles a moment after process exit; antivirus scanners do too.
                last = e;
                try
                {
                    Thread.sleep(RETRY_MILLIS);
                }
                catch (final InterruptedException interrupted)
                {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        out.println("FAIL " + what + " : " + last);
        return false;
    }

    /** File operation that may throw. Compiles to {@code ApplyMain$IoAction.class}, extracted together with this class. */
    @FunctionalInterface
    public interface IoAction
    {
        void run() throws IOException;
    }
}
