package org.example.delivery.fulfillment;

import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;

import org.example.delivery.web.ApiProblems;
import org.springframework.http.HttpStatus;

import static org.example.delivery.fulfillment.ParcelStateMachine.Stage.*;

public final class ParcelStateMachine {
    public enum Stage {
        EXPECTED, QUARANTINED, IN_STATION, OUT_FOR_DELIVERY, PENDING_STATION_RETURN,
        STATION_RETURNED, RETURNED_UPSTREAM, DAMAGED_CLOSED, IN_TRANSFER, AT_PICKUP_STATION, DELIVERED
    }

    public enum Action {
        RECEIVE, RECEIVE_EXPECTED, VOID_RECEIPT, QUARANTINE, RELEASE_QUARANTINE, RETURN_UPSTREAM, CLOSE_DAMAGE, PICK_UP, RETURN_LOAD,
        DELIVER, FAIL_DELIVERY, RECEIVE_FAILED_RETURN, SEND_TO_STATION, RECEIVE_AT_STATION,
        RECEIVE_TRANSFER_RETURN, STATION_PICKUP
    }

    private static final Map<Action, Transition> TRANSITIONS = transitions();

    private static final Set<Stage> INTERCEPTABLE = Set.of(EXPECTED, QUARANTINED, IN_STATION, OUT_FOR_DELIVERY,
            PENDING_STATION_RETURN, STATION_RETURNED, IN_TRANSFER, AT_PICKUP_STATION);

    private ParcelStateMachine() {}

    public static void requireInterceptable(String current) {
        if (!allows(current, INTERCEPTABLE)) {
            throw conflict();
        }
    }

    public static String advance(String current, Action action) {
        var transition = TRANSITIONS.get(action);
        if (!allows(current, transition.sources())) {
            throw conflict();
        }
        return transition.target().name();
    }

    private static boolean allows(String current, Set<Stage> stages) {
        return stages.stream().anyMatch(stage -> stage.name().equals(current));
    }

    private static ApiProblems.Failure conflict() {
        return new ApiProblems.Failure(HttpStatus.CONFLICT, "PARCEL_STATE_CONFLICT",
                "包裹当前状态不允许此操作，请刷新后核对。");
    }

    // Use after validating the action against the locked row earlier in the same transaction.
    public static String target(Action action) {
        return TRANSITIONS.get(action).target().name();
    }

    private static Map<Action, Transition> transitions() {
        var transitions = new EnumMap<Action, Transition>(Action.class);
        transitions.put(Action.RECEIVE, new Transition(Set.of(EXPECTED, STATION_RETURNED, RETURNED_UPSTREAM), IN_STATION));
        transitions.put(Action.RECEIVE_EXPECTED, new Transition(Set.of(EXPECTED), IN_STATION));
        transitions.put(Action.VOID_RECEIPT, new Transition(Set.of(IN_STATION), EXPECTED));
        transitions.put(Action.QUARANTINE, new Transition(Set.of(EXPECTED, STATION_RETURNED, RETURNED_UPSTREAM), QUARANTINED));
        transitions.put(Action.RELEASE_QUARANTINE, new Transition(Set.of(QUARANTINED), IN_STATION));
        transitions.put(Action.RETURN_UPSTREAM, new Transition(Set.of(QUARANTINED), RETURNED_UPSTREAM));
        transitions.put(Action.CLOSE_DAMAGE, new Transition(Set.of(QUARANTINED), DAMAGED_CLOSED));
        transitions.put(Action.PICK_UP, new Transition(Set.of(IN_STATION), OUT_FOR_DELIVERY));
        transitions.put(Action.RETURN_LOAD, new Transition(Set.of(OUT_FOR_DELIVERY), IN_STATION));
        transitions.put(Action.DELIVER, new Transition(Set.of(OUT_FOR_DELIVERY), DELIVERED));
        transitions.put(Action.FAIL_DELIVERY, new Transition(Set.of(OUT_FOR_DELIVERY), PENDING_STATION_RETURN));
        transitions.put(Action.RECEIVE_FAILED_RETURN, new Transition(Set.of(PENDING_STATION_RETURN), STATION_RETURNED));
        transitions.put(Action.SEND_TO_STATION, new Transition(Set.of(IN_STATION), IN_TRANSFER));
        transitions.put(Action.RECEIVE_AT_STATION, new Transition(Set.of(IN_TRANSFER), AT_PICKUP_STATION));
        transitions.put(Action.RECEIVE_TRANSFER_RETURN, new Transition(Set.of(IN_TRANSFER), STATION_RETURNED));
        transitions.put(Action.STATION_PICKUP, new Transition(Set.of(AT_PICKUP_STATION), DELIVERED));
        return Collections.unmodifiableMap(transitions);
    }

    private record Transition(Set<Stage> sources, Stage target) {}
}
