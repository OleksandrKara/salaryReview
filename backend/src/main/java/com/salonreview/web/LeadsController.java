package com.salonreview.web;

import com.salonreview.config.AppUserPrincipal;
import com.salonreview.marketing.LeadFollowUpService;
import com.salonreview.marketing.LeadFollowUpService.EventRequest;
import com.salonreview.marketing.LeadFollowUpService.LeadDetail;
import com.salonreview.marketing.LeadFollowUpService.LeadView;
import com.salonreview.marketing.LeadFollowUpService.UpdateRequest;
import com.salonreview.marketing.LeadOwnerService;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.service.UserPermissionService;
import com.salonreview.service.UserPermissionService.LeadsScope;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;

/** Leads CRM (owner/manager, gated in SecurityConfig). */
@RestController
@RequestMapping("/api/leads")
public class LeadsController {

    private final LeadFollowUpService leads;
    private final com.salonreview.marketing.LeadFunnelService funnels;

    private final UserPermissionService permissions;
    private final CurrentBusinessContext business;
    private final LeadOwnerService owners;
    private final com.salonreview.marketing.LeadIntakeService intake;

    public LeadsController(LeadFollowUpService leads, com.salonreview.marketing.LeadFunnelService funnels, UserPermissionService permissions,
                           CurrentBusinessContext business, LeadOwnerService owners, com.salonreview.marketing.LeadIntakeService intake) {
        this.intake = intake;
        this.owners = owners;
        this.leads = leads;
        this.funnels = funnels;
        this.permissions = permissions;
        this.business = business;
    }

    private boolean academyOnly(AppUserPrincipal me) {
        return me != null && permissions.leadsScope(me.getUserId(), me.getRole(), business.id()) == LeadsScope.ACADEMY;
    }

    /** Academy-only users reach academy leads and the shared Outdated archive, nothing else. */
    private void guard(long id, AppUserPrincipal me) {
        if (academyOnly(me) && !leads.isAcademy(id) && !leads.isOutdated(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such lead");
    }

    @GetMapping
    public List<LeadView> list(@RequestParam(required = false) String status, @AuthenticationPrincipal AppUserPrincipal me) {
        List<LeadView> all = leads.list(status);
        return academyOnly(me) ? all.stream().filter(LeadView::academy).toList() : all;
    }

    private LeadFollowUpService.LeadFilter filter(java.util.List<String> source, java.util.List<String> status, String createdFrom, String createdTo,
                                                   String activityFrom, String activityTo, String sort, String dir, AppUserPrincipal me) {
        if (sort != null && !sort.isBlank() && !"created".equals(sort) && !"activity".equals(sort)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad sort");
        return new LeadFollowUpService.LeadFilter(source, status, day(createdFrom), day(createdTo), day(activityFrom), day(activityTo),
                sort == null || sort.isBlank() ? null : sort, "asc".equals(dir), academyOnly(me));
    }

    private static java.time.LocalDate day(String v) {
        if (v == null || v.isBlank()) return null;
        try { return java.time.LocalDate.parse(v); } catch (java.time.format.DateTimeParseException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad date"); }
    }

    /** Server-side filtered and sorted leads list (HubSpot-style filters). Dates are Los Angeles calendar days. */
    @GetMapping("/search")
    public LeadFollowUpService.SearchPage search(@RequestParam(required = false) java.util.List<String> source, @RequestParam(required = false) java.util.List<String> status,
                                                 @RequestParam(required = false) String createdFrom, @RequestParam(required = false) String createdTo,
                                                 @RequestParam(required = false) String activityFrom, @RequestParam(required = false) String activityTo,
                                                 @RequestParam(required = false) String sort, @RequestParam(required = false) String dir,
                                                 @RequestParam(defaultValue = "0") int offset, @RequestParam(defaultValue = "1000") int limit,
                                                 @AuthenticationPrincipal AppUserPrincipal me) {
        return leads.search(filter(source, status, createdFrom, createdTo, activityFrom, activityTo, sort, dir, me), offset, limit);
    }

    @GetMapping("/filter-options")
    public LeadFollowUpService.FilterOptions filterOptions(@RequestParam(required = false) String createdFrom, @RequestParam(required = false) String createdTo,
                                                           @RequestParam(required = false) String activityFrom, @RequestParam(required = false) String activityTo,
                                                           @AuthenticationPrincipal AppUserPrincipal me) {
        return leads.filterOptions(filter(null, null, createdFrom, createdTo, activityFrom, activityTo, null, null, me));
    }

    /** Pre-CRM archive, visible to everyone who has access to leads. */
    @GetMapping("/outdated")
    public LeadFollowUpService.OutdatedPage outdated(@RequestParam(required = false) String q, @RequestParam(required = false) String seg,
                                                     @RequestParam(defaultValue = "0") int page, @AuthenticationPrincipal AppUserPrincipal me) {
        return leads.outdated(q, seg, page);
    }

    private record CachedCount(long at, int count) {}

    private final java.util.concurrent.ConcurrentHashMap<String, CachedCount> counts = new java.util.concurrent.ConcurrentHashMap<>();

    /** Leads that need a human now: every new lead plus open ones whose callback is due. */
    @GetMapping("/action-count")
    public Map<String, Integer> actionCount(@AuthenticationPrincipal AppUserPrincipal me) {
        String key = business.id() + ":" + academyOnly(me);
        long nowMs = System.currentTimeMillis();
        CachedCount hit = counts.get(key);
        if (hit != null && nowMs - hit.at() < 30_000) return Map.of("count", hit.count());
        java.time.Instant now = java.time.Instant.ofEpochMilli(nowMs);
        int n = (int) list(null, me).stream().filter(l -> needsAction(l, now)).count();
        counts.put(key, new CachedCount(nowMs, n));
        return Map.of("count", n);
    }

    public static boolean needsAction(LeadView l, java.time.Instant now) {
        boolean overdue = ("NEW".equals(l.status()) || "CONTACTED".equals(l.status())) && l.callbackAt() != null
                && !java.time.Instant.parse(l.callbackAt()).isAfter(now);
        return overdue || "NEW".equals(l.status());
    }

    @GetMapping("/lost-report")
    public LeadFollowUpService.LostReport lostReport(@RequestParam(defaultValue = "90") int days,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate to,
            @AuthenticationPrincipal AppUserPrincipal me) {
        if (academyOnly(me)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "not available");
        return leads.lostReport(days, from, to);
    }

    @GetMapping("/lookup")
    public Map<String, Long> lookup(@RequestParam String phone, @AuthenticationPrincipal AppUserPrincipal me) {
        Long id = leads.lookupByPhone(phone);
        if (id != null && academyOnly(me) && !leads.isAcademy(id)) id = null;
        return id == null ? Map.of() : Map.of("id", id);
    }

    public record FromChatRequest(String phone) {}

    /** "Create lead" from a chat nobody has a lead for: reuses the intake path, so Square gets the profile and source and nothing is duplicated. */
    @PostMapping("/from-chat")
    public Map<String, Long> fromChat(@RequestBody FromChatRequest req, @AuthenticationPrincipal AppUserPrincipal me) {
        if (academyOnly(me)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "not allowed");
        if (req == null || req.phone() == null || req.phone().isBlank()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "phone is required");
        Long existing = leads.lookupByPhone(req.phone());
        if (existing == null) {
            intake.capture(new com.salonreview.marketing.LeadIntakeService.Lead(business.id(), "Chat", null, req.phone(), null, null,
                    "Created from the needs-reply queue", null));
            existing = leads.lookupByPhone(req.phone());
        }
        if (existing == null) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "lead could not be created");
        return Map.of("id", existing);
    }

    @GetMapping("/{id}")
    public LeadDetail detail(@PathVariable long id, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        return leads.detail(id);
    }

    public record NameRequest(String name) {}

    @PutMapping("/{id}/name")
    public LeadFollowUpService.NameInfo rename(@PathVariable long id, @RequestBody NameRequest req, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        try {
            return leads.renameLead(id, req.name());
        } catch (com.salonreview.marketing.MarketingContactsService.NameChangeException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    @GetMapping(value = "/{id}/emails/{emailId}", produces = "text/html")
    public String emailHtml(@PathVariable long id, @PathVariable long emailId, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        return leads.emailHtml(id, emailId);
    }

    @GetMapping("/{id}/attachments/{attachmentId}")
    public ResponseEntity<byte[]> attachment(@PathVariable long id, @PathVariable long attachmentId,
                                             @RequestParam(defaultValue = "false") boolean download,
                                             @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        return leads.emailAttachment(id, attachmentId)
                .map(f -> com.salonreview.attachment.AttachmentResponses.of(f, download,
                        org.springframework.http.CacheControl.maxAge(java.time.Duration.ofHours(1)).cachePrivate()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    @GetMapping("/recording/{touchId}")
    public ResponseEntity<org.springframework.core.io.Resource> recording(@PathVariable long touchId, @AuthenticationPrincipal AppUserPrincipal me) {
        if (academyOnly(me)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "not available");
        return ResponseEntity.ok().contentType(org.springframework.http.MediaType.parseMediaType("audio/ogg"))
                .body(new org.springframework.core.io.ByteArrayResource(leads.recordingBytes(touchId)));
    }

    @PatchMapping("/{id}")
    public ResponseEntity<Void> update(@PathVariable long id, @RequestBody UpdateRequest req,
                                       @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        boolean takeOutOfArchive = academyOnly(me) && business.id() == 2L && leads.isOutdated(id) && req.status() != null;
        leads.update(id, req, me == null ? null : me.getUsername());
        if (takeOutOfArchive) leads.setAcademy(id, true);
        return ResponseEntity.noContent().build();
    }

    public record AcademyRequest(Boolean value) {}

    @PutMapping("/{id}/academy")
    public ResponseEntity<Void> setAcademy(@PathVariable long id, @RequestBody AcademyRequest req, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        leads.setAcademy(id, req.value());
        return ResponseEntity.noContent().build();
    }

    public record AttemptRequest(String channel) {}

    @PostMapping("/{id}/attempts")
    public ResponseEntity<Void> attempt(@PathVariable long id, @RequestBody(required = false) AttemptRequest req,
                                        @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        leads.recordAttempt(id, req == null ? null : req.channel(), me == null ? null : me.getUsername());
        return ResponseEntity.noContent().build();
    }

    /** "Handled" on a needs-reply row: the client was answered outside SMS; works for a lead in any status. */
    @PostMapping("/{id}/handled")
    public ResponseEntity<Void> handled(@PathVariable long id, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        leads.markHandled(id, me == null ? null : me.getUsername());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/reached-out")
    public ResponseEntity<Void> reachedOut(@PathVariable long id, @RequestBody(required = false) LeadFollowUpService.ReachedOutRequest req,
                                           @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        leads.reachedOut(id, req, me == null ? null : me.getUsername());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{id}/reminders")
    public List<LeadFollowUpService.Reminder> reminders(@PathVariable long id, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        return leads.reminders(leads.lead(id).id());
    }

    @PostMapping("/{id}/reminders")
    public LeadFollowUpService.Reminder addReminder(@PathVariable long id, @RequestBody LeadFollowUpService.ReminderRequest req,
                                                    @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        return leads.addReminder(id, req, me == null ? null : me.getUsername());
    }

    @PatchMapping("/{id}/reminders/{reminderId}")
    public ResponseEntity<Void> editReminder(@PathVariable long id, @PathVariable long reminderId, @RequestBody LeadFollowUpService.ReminderRequest req,
                                             @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        leads.editReminder(id, reminderId, req, me == null ? null : me.getUsername());
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}/reminders/{reminderId}")
    public ResponseEntity<Void> deleteReminder(@PathVariable long id, @PathVariable long reminderId, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        leads.deleteReminder(id, reminderId, me == null ? null : me.getUsername());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/events")
    public ResponseEntity<Void> addEvent(@PathVariable long id, @RequestBody EventRequest req,
                                         @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        leads.addManualEvent(id, req, me == null ? null : me.getUsername());
        return ResponseEntity.noContent().build();
    }

    /** Funnel status for every lead the caller can see (list chips). */
    @GetMapping("/funnels")
    public Map<Long, List<com.salonreview.marketing.LeadFunnelService.Funnel>> allFunnels(@AuthenticationPrincipal AppUserPrincipal me) {
        return funnels.forLeads(business.id(), list(null, me));
    }

    /** Quick-glance icons (VIP, consent, warnings, review clicks, place) for every lead in the list. */
    @GetMapping("/badges")
    public Map<Long, LeadFollowUpService.ListBadge> allBadges(@AuthenticationPrincipal AppUserPrincipal me) {
        return leads.listBadges(list(null, me));
    }

    @GetMapping("/{id}/funnels")
    public List<com.salonreview.marketing.LeadFunnelService.Funnel> leadFunnels(@PathVariable long id, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        return funnels.forLead(business.id(), leads.lead(id));
    }

    @PostMapping("/{id}/funnels/academy/apply")
    public ResponseEntity<Void> applyAcademy(@PathVariable long id,
                                             @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        funnels.applyAcademy(business.id(), id, me == null ? null : me.getUsername());
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/resolve")
    public Map<String, Long> resolve(@RequestParam(required = false) Long academy, @RequestParam(required = false) Long consult,
                                     @AuthenticationPrincipal AppUserPrincipal me) {
        Long lead = academy != null ? funnels.resolveLead(business.id(), "academy", academy)
                : consult != null ? funnels.resolveLead(business.id(), "consult", consult) : null;
        if (lead == null) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        guard(lead, me);
        return Map.of("id", lead);
    }

    @PostMapping("/{id}/funnels/{key}/stop")
    public ResponseEntity<Void> stopFunnel(@PathVariable long id, @PathVariable String key,
                                           @RequestBody(required = false) Map<String, String> body,
                                           @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        funnels.stop(business.id(), id, key, me == null ? null : me.getUsername(), body == null ? null : body.get("note"));
        return ResponseEntity.noContent().build();
    }

    public record OwnersView(Map<Long, LeadOwnerService.Owner> owners, List<LeadOwnerService.Candidate> candidates, Long academyDefault,
                             boolean canSetDefault, long meId, boolean meIsTeam, List<Long> mine) {}

    /** Owner of every lead the caller can see, who can be picked, and which leads are the caller's own. */
    @GetMapping("/owners")
    public OwnersView allOwners(@AuthenticationPrincipal AppUserPrincipal me) {
        Map<Long, LeadOwnerService.Owner> map = owners.forLeads(list(null, me), me == null ? null : me.getUserId());
        boolean team = me != null && !academyOnly(me);
        long meId = me == null ? 0 : me.getUserId();
        return new OwnersView(map, owners.candidates(me == null ? null : me.getUserId()), owners.academyDefault(), me != null && "OWNER".equals(me.getRole().name()),
                meId, team, owners.mine(map, meId, team));
    }

    public record OwnerCard(LeadOwnerService.Owner owner, List<LeadOwnerService.Candidate> candidates, Long academyDefault, long meId) {}

    @GetMapping("/{id}/owner")
    public OwnerCard leadOwner(@PathVariable long id, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        LeadOwnerService.Info i = owners.info(id, me == null ? null : me.getUserId());
        return new OwnerCard(i.owner(), i.candidates(), i.academyDefault(), me == null ? 0 : me.getUserId());
    }

    @PutMapping("/{id}/owner")
    public ResponseEntity<Void> setOwner(@PathVariable long id, @RequestBody Map<String, Long> body, @AuthenticationPrincipal AppUserPrincipal me) {
        guard(id, me);
        owners.assign(id, body == null ? null : body.get("userId"), me == null ? null : me.getUsername(), me == null ? null : me.getUserId());
        return ResponseEntity.noContent().build();
    }

    /** Who owns Academy leads nobody was assigned to (e.g. the owner while Anastasia is away). Owner role only. */
    @PutMapping("/owners/default")
    public ResponseEntity<Void> setAcademyDefault(@RequestBody Map<String, Long> body, @AuthenticationPrincipal AppUserPrincipal me) {
        if (me == null || !"OWNER".equals(me.getRole().name())) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "owner only");
        Long uid = body == null ? null : body.get("userId");
        if (uid == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "userId required");
        owners.setAcademyDefault(uid, me.getUsername(), me.getUserId());
        return ResponseEntity.noContent().build();
    }
}
