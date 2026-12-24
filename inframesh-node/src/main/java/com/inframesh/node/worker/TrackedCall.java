package com.inframesh.node.worker;

import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import reactor.core.publisher.Flux;

import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * One inference call - DIRECT or OUTBOUND - and the work its handler described with {@link WorkerCalls}. The call has ended when its
 * handling is over <em>and</em> none of that work still runs. Internal to the SDK: applications use {@link WorkerCalls}.
 */
public final class TrackedCall {

    private static final ThreadLocal<TrackedCall> CURRENT = new ThreadLocal<>();
    private static final boolean REACTOR = reactorPresent();

    private final Runnable onDeclared;
    // Guarded by this.
    private int blockingWork;
    private boolean declared;
    private boolean over;
    private boolean endKnown;
    private Consumer<Boolean> onEnd;

    /** @param onDeclared run once, when the handler first describes its work, before that work starts */
    public TrackedCall(Runnable onDeclared) {
        this.onDeclared = onDeclared;
    }

    /** The call whose handler is being called on this thread, or {@code null}. */
    static TrackedCall current() {
        return CURRENT.get();
    }

    /** Calls the handler so that {@link WorkerCalls} used on this thread meanwhile belongs to this call. */
    public <T> T handle(Supplier<T> handler) {
        bind();
        try {
            return handler.get();
        } finally {
            unbind();
        }
    }

    /** {@link #handle} for a caller that cannot use a lambda: {@link WorkerCalls} on this thread belongs to this call until {@link #unbind}. */
    void bind() {
        CURRENT.set(this);
    }

    static void unbind() {
        CURRENT.remove();
    }

    /** Subscribes so that {@link WorkerCalls} used anywhere in {@code source} belongs to this call. */
    public <T> void subscribe(Publisher<T> source, Subscriber<T> subscriber) {
        handle(() -> {
            if (REACTOR) {
                WithContext.subscribe(source, subscriber, this);
            } else {
                source.subscribe(subscriber);
            }
            return null;
        });
    }

    /** The handler describes its work: the end of the call is known even after a cancel. */
    void declare() {
        synchronized (this) {
            if (declared || over) {
                return;
            }
            declared = true;
        }
        onDeclared.run();
    }

    /** False: the call is already over, the work must not start. */
    synchronized boolean enter() {
        if (over) {
            return false;
        }
        blockingWork++;
        return true;
    }

    void exit() {
        Consumer<Boolean> ended;
        synchronized (this) {
            blockingWork--;
            ended = over && blockingWork == 0 ? onEnd : null;
        }
        if (ended != null) {
            ended.accept(endKnown);
        }
    }

    /**
     * The handling is over; only the first call counts.
     *
     * @param known false if it was cancelled, which by itself does not say that the work stopped
     * @param onEnd run once, when none of the described work runs any more: now, or on the thread of the last work. Its argument tells
     *              whether the end is known - {@code known}, or the handler described its work
     */
    public void over(boolean known, Consumer<Boolean> onEnd) {
        synchronized (this) {
            if (over) {
                return;
            }
            over = true;
            endKnown = known || declared;
            this.onEnd = onEnd;
            if (blockingWork > 0) {
                return;
            }
        }
        onEnd.accept(endKnown);
    }

    /** Whether the handler described its work. */
    public synchronized boolean declared() {
        return declared;
    }

    private static boolean reactorPresent() {
        try {
            Class.forName("reactor.core.publisher.Flux", false, TrackedCall.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    // Reactor is optional for an OUTBOUND node - loaded only where it is present.
    private static final class WithContext {

        static <T> void subscribe(Publisher<T> source, Subscriber<T> subscriber, TrackedCall call) {
            Flux.from(source).contextWrite(context -> context.put(WorkerCalls.CONTEXT_KEY, call)).subscribe(subscriber);
        }
    }
}
