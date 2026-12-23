package org.shareok.deposit.api;

import java.util.List;
import java.util.UUID;
import org.shareok.deposit.service.DepositRepository;
import org.shareok.deposit.service.OperatorService;
import org.shareok.deposit.target.TargetId;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Staff and operator calls (runbook: pausing and resuming a target, re-driving a failed deposit).
 * Staff only: anyone else gets 403. The same actions are on the staff page, /deposit/staff.
 */
@RestController
@RequestMapping("/api")
public class StaffApiController {

    private final OperatorService ops;
    private final ActorResolver actors;

    public StaffApiController(OperatorService ops, ActorResolver actors) {
        this.ops = ops;
        this.actors = actors;
    }

    public record PauseRequest(String reason) {
    }

    public record Changed(boolean changed) {
    }

    @GetMapping("/staff/overview")
    public OperatorService.Overview overview(Authentication auth) {
        return ops.overview(actors.resolve(auth));
    }

    @PostMapping("/targets/{id}/pause")
    public Changed pause(@PathVariable String id, @RequestBody PauseRequest body, Authentication auth) {
        return new Changed(ops.pause(new TargetId(id), body == null ? null : body.reason(), actors.resolve(auth)));
    }

    @PostMapping("/targets/{id}/resume")
    public Changed resume(@PathVariable String id, Authentication auth) {
        return new Changed(ops.resume(new TargetId(id), actors.resolve(auth)));
    }

    @GetMapping("/targets/{id}/history")
    public List<DepositRepository.Event> targetHistory(@PathVariable String id, Authentication auth) {
        return ops.targetHistory(new TargetId(id), actors.resolve(auth));
    }

    /** Re-drives a failed deposit now; answers with its state afterwards. */
    @PostMapping("/deposits/{id}/retry")
    public ResponseEntity<DepositController.DepositView> retry(@PathVariable UUID id, Authentication auth) {
        var d = ops.retry(id, actors.resolve(auth));
        return ResponseEntity.ok(DepositController.DepositView.of(d, List.of()));
    }

    /** Continues a deposit stuck part-way through sending. */
    @PostMapping("/deposits/{id}/continue")
    public ResponseEntity<DepositController.DepositView> continueSending(@PathVariable UUID id, Authentication auth) {
        var d = ops.continueSending(id, actors.resolve(auth));
        return ResponseEntity.ok(DepositController.DepositView.of(d, List.of()));
    }

    /** Puts a wrongly returned (REJECTED) deposit back in review; 409 if the repository no longer has the item. */
    @PostMapping("/deposits/{id}/reopen")
    public ResponseEntity<DepositController.DepositView> reopen(@PathVariable UUID id, Authentication auth) {
        var d = ops.reopenRejected(id, actors.resolve(auth));
        return ResponseEntity.ok(DepositController.DepositView.of(d, List.of()));
    }

    @GetMapping("/deposits/{id}/history")
    public List<DepositRepository.Event> history(@PathVariable UUID id, Authentication auth) {
        return ops.history(id, actors.resolve(auth));
    }
}
