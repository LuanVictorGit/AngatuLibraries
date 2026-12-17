package br.com.angatusistemas.lib.antibot;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * How one protected action behaves. {@link #standard()} is an invisible proof of work that escalates with risk;
 * {@link #sensitive()} also asks for the checkbox from the start, for actions that cost money or a phone's SIM.
 * {@link #perSubject} and {@link #global} add quotas, counted in fixed windows when the proof is spent: they are
 * what bounds the volume, since a proof of work only slows a determined script. A quota is counted in the
 * application's own database; it does not see other systems sharing the same gateway.
 *
 * @author Angatu Sistemas
 */
public final class AntiBotPolicy {

    // At most limit accepted proofs in each window of this length, aligned to the clock.
    public record Quota(int limit, Duration window) {

        public Quota {
            Objects.requireNonNull(window, "window");
            if (limit < 1 || window.toMillis() < 1000) {
                throw new IllegalArgumentException("A quota needs a positive limit and a window of at least 1 s");
            }
        }
    }

    private final boolean alwaysConfirm;
    private final int surgeThreshold;
    private final List<Quota> subjectQuotas;
    private final List<Quota> globalQuotas;

    private AntiBotPolicy(boolean alwaysConfirm, int surgeThreshold, List<Quota> subjectQuotas,
                          List<Quota> globalQuotas) {
        this.alwaysConfirm = alwaysConfirm;
        this.surgeThreshold = surgeThreshold;
        this.subjectQuotas = List.copyOf(subjectQuotas);
        this.globalQuotas = List.copyOf(globalQuotas);
    }

    public static AntiBotPolicy standard() {
        return new AntiBotPolicy(false, 300, List.of(), List.of());
    }

    public static AntiBotPolicy sensitive() {
        return new AntiBotPolicy(true, 100, List.of(), List.of());
    }

    // Spent proofs of this action, in ten minutes, above which every visitor gets the checkbox; 0 turns it off.
    public AntiBotPolicy surgeThreshold(int threshold) {
        return new AntiBotPolicy(alwaysConfirm, Math.max(0, threshold), subjectQuotas, globalQuotas);
    }

    // Quota for each destination (phone in E.164, e-mail) passed to AntiBot.require; letter case is ignored.
    public AntiBotPolicy perSubject(int limit, Duration window) {
        return new AntiBotPolicy(alwaysConfirm, surgeThreshold, with(subjectQuotas, limit, window), globalQuotas);
    }

    // Quota for the action as a whole, whoever asks.
    public AntiBotPolicy global(int limit, Duration window) {
        return new AntiBotPolicy(alwaysConfirm, surgeThreshold, subjectQuotas, with(globalQuotas, limit, window));
    }

    public boolean alwaysConfirm() {
        return alwaysConfirm;
    }

    public int surgeThreshold() {
        return surgeThreshold;
    }

    public List<Quota> subjectQuotas() {
        return subjectQuotas;
    }

    public List<Quota> globalQuotas() {
        return globalQuotas;
    }

    private static List<Quota> with(List<Quota> quotas, int limit, Duration window) {
        List<Quota> next = new ArrayList<>(quotas);
        next.add(new Quota(limit, window));
        return next;
    }
}
