package com.ergo.connect.quotation.domain;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ergo.connect.common.audit.AuditLogService;
import com.ergo.connect.common.event.NotificationKind;
import com.ergo.connect.common.event.Notifier;
import com.ergo.connect.common.event.Recipients;
import com.ergo.connect.common.event.SuspensionEffects;
import com.ergo.connect.common.security.CompanyType;
import com.ergo.connect.common.security.ModuleAccess.Module;
import com.ergo.connect.common.security.ModuleSwitch;
import com.ergo.connect.common.security.Role;
import com.ergo.connect.masterdata.api.Directory;
import com.ergo.connect.quotation.domain.CustomerQuoteDtos.ResponseStatus;
import com.ergo.connect.rfq.api.RfqApi;
import com.ergo.connect.rfq.api.RfqApi.RfqRef;

/**
 * What a company's suspension does to running RFQs and quotations (client question 18, decisions D1, D5, D6;
 * ARCHITECTURE.md §8 2026-12-03). Runs in the suspension's own transaction: a failure anywhere changes nothing. Lifting
 * a suspension restores nothing; the preview walks the same path without changing anything.
 * <ul>
 * <li>A customer (18a, 18c): every unfinished RFQ is cancelled, except one with an approved part, which ends as approved
 * and closes only its undecided parts (D6). A quotation waiting for its answer is withdrawn.
 * <li>A supplier (18b, D5): its undecided quotes on RFQs still out are taken back, like a recall. A quotation waiting for
 * the customer that carries one of them is withdrawn: the other suppliers' parts return to "selected" so ERGO can
 * reissue, and the customer is told a revised quotation follows, never why. Decided parts stay as they are.
 * </ul>
 * ERGO hears about every RFQ changed; suppliers are told nothing (a taken-back quote leaves their list, as a recall does).
 */
@Service
@Transactional
class SuspensionEffectsService implements SuspensionEffects {

	private static final Recipients ERGO_ON_THE_RFQ = Recipients.ergo(Role.ERGO_ADMIN, Role.ERGO_RFQ, Role.ERGO_KAM);

	private final InvitationRepository invitations;

	private final CustomerQuoteRepository customerQuotes;

	private final CustomerQuoteLineRepository lines;

	private final QuoteService quoteService;

	private final RfqApi rfqs;

	private final Directory directory;

	private final AuditLogService audit;

	private final Notifier notifier;

	SuspensionEffectsService(InvitationRepository invitations, CustomerQuoteRepository customerQuotes,
			CustomerQuoteLineRepository lines, QuoteService quoteService, RfqApi rfqs, Directory directory,
			AuditLogService audit, Notifier notifier) {
		this.invitations = invitations;
		this.customerQuotes = customerQuotes;
		this.lines = lines;
		this.quoteService = quoteService;
		this.rfqs = rfqs;
		this.directory = directory;
		this.audit = audit;
		this.notifier = notifier;
	}

	@Override
	public Impact preview(long companyId, CompanyType type) {
		return run(companyId, type, false);
	}

	@Override
	public Impact apply(long companyId, CompanyType type) {
		return run(companyId, type, true);
	}

	private Impact run(long companyId, CompanyType type, boolean apply) {
		ModuleSwitch.requireWritable(Module.QUOTATION, Module.RFQ); // refused outright, before anything is changed
		return switch (type) {
			case CUSTOMER -> customer(companyId, apply);
			case SUPPLIER -> supplier(companyId, apply);
			case ERGO -> new Impact(0, 0, 0, 0);
		};
	}

	private Impact customer(long customerId, boolean apply) {
		if (apply) {
			// a fixed reason on the RFQs' own trail: Management's words stay with the company (client: ERGO-only)
			audit.reason("The customer was suspended");
		}
		int cancelled = 0;
		int endedApproved = 0;
		int withdrawn = 0;
		List<Long> ids = rfqs.unfinishedRfqsOf(customerId);
		Parts parts = read(ids, apply);
		for (long rfqId : ids) {
			List<Invitation> all = parts.of(rfqId);
			boolean approved = all.stream().anyMatch(i -> i.status == QuoteStatus.CUSTOMER_APPROVED);
			if (apply && !rfqs.endForSuspension(rfqId, approved)) {
				continue; // it finished in the meantime
			}
			boolean quotationWithdrawn = withdrawOpenQuotation(parts.openQuotation(rfqId), all, null, apply);
			if (approved) {
				endedApproved++;
				if (apply) { // its undecided parts close (D6), as when the customer decides a part
					all.stream().filter(i -> QuoteStatus.EDITABLE.contains(i.status)).forEach(i -> {
						i.status = QuoteStatus.CLOSED;
						i.quoteEditOpen = false;
					});
				}
			}
			else {
				cancelled++;
			}
			withdrawn += quotationWithdrawn ? 1 : 0;
			if (apply) {
				tellErgo(rfqId, (approved ? "Ended as approved" : "Cancelled") + ": the customer is suspended"
						+ (quotationWithdrawn ? "; the quotation waiting for its answer was withdrawn" : ""));
			}
		}
		return new Impact(cancelled, endedApproved, withdrawn, 0);
	}

	private Impact supplier(long supplierId, boolean apply) {
		if (apply) {
			audit.reason("The supplier was suspended");
		}
		String supplierName = directory.company(supplierId).map(Directory.CompanyRef::name).orElse("The supplier");
		int withdrawn = 0;
		int takenBack = 0;
		List<Long> ids = invitations.rfqIdsOf(supplierId, QuoteStatus.UNDECIDED);
		Parts parts = read(ids, apply);
		for (long rfqId : ids) {
			RfqRef rfq = rfqs.forErgo(rfqId);
			if (!rfq.quotingOpen()) {
				continue; // a finished RFQ keeps its record as it is
			}
			List<Invitation> all = parts.of(rfqId);
			List<Invitation> its = all.stream()
				.filter(i -> i.supplierCompanyId == supplierId && QuoteStatus.UNDECIDED.contains(i.status))
				.toList();
			if (its.isEmpty()) {
				continue;
			}
			boolean quotationWithdrawn = withdrawOpenQuotation(parts.openQuotation(rfqId), all,
					its.stream().map(i -> i.id).collect(Collectors.toSet()), apply);
			withdrawn += quotationWithdrawn ? 1 : 0;
			takenBack += its.size();
			if (!apply) {
				continue;
			}
			for (Invitation i : its) { // after the withdrawal: its own parts there do not go back to "selected"
				i.status = QuoteStatus.RECALLED;
				i.recallReason = "The supplier was suspended";
				i.quoteEditOpen = false;
			}
			quoteService.progress(rfqId);
			tellErgo(rfqId, "%d quote%s of %s taken back: the supplier is suspended%s".formatted(its.size(),
					its.size() == 1 ? "" : "s", supplierName,
					quotationWithdrawn ? "; the quotation waiting for the customer was withdrawn" : ""));
			if (quotationWithdrawn) {
				notifier.send(NotificationKind.CUSTOMER_QUOTE_WITHDRAWN, "rfq", rfqId, rfq.number(), null,
						Recipients.company(rfq.customerCompanyId(),
								CustomerQuoteService.CUSTOMER_RESPONDERS.toArray(Role[]::new)));
			}
		}
		return new Impact(0, 0, withdrawn, takenBack);
	}

	/** The RFQs' parts and the quotation each has waiting for the customer (the newest open one). */
	private record Parts(Map<Long, List<Invitation>> invitations, Map<Long, CustomerQuote> open) {

		List<Invitation> of(long rfqId) {
			return invitations.getOrDefault(rfqId, List.of());
		}

		CustomerQuote openQuotation(long rfqId) {
			return open.get(rfqId);
		}
	}

	/** One query each for all the RFQs (DT-020: one batch per RFQ took 8.5 s at 2,513 RFQs). When applying, every RFQ is
	 * locked first, in the order {@code ids} come in (ascending, as every suspension locks them): a customer answering or
	 * ERGO selecting at this moment waits, and nothing is read before its lock. */
	private Parts read(List<Long> ids, boolean apply) {
		if (ids.isEmpty()) {
			return new Parts(Map.of(), Map.of());
		}
		if (apply) {
			ids.forEach(quoteService::lockRfq);
		}
		return new Parts(invitations.findByRfqIdIn(ids).stream().collect(Collectors.groupingBy(i -> i.rfqId)),
				customerQuotes.findByRfqIdIn(ids).stream()
					.filter(q -> ResponseStatus.OPEN.contains(q.responseStatus))
					.collect(Collectors.toMap(q -> q.rfqId, q -> q, (a, b) -> a.id > b.id ? a : b)));
	}

	/**
	 * The quotation still waiting for the customer's answer on this RFQ is withdrawn, its parts back to the selected
	 * quote ({@link ResponseStatus#partStatus}); with {@code onlyIfCarrying}, only when one of those quotes is in it.
	 */
	private boolean withdrawOpenQuotation(CustomerQuote open, List<Invitation> all, Set<Long> onlyIfCarrying, boolean apply) {
		if (open == null) {
			return false;
		}
		Set<Long> quoted = lines.findBySubmissionIdIn(List.of(open.id)).stream().map(l -> l.assignmentId)
			.collect(Collectors.toSet());
		if (onlyIfCarrying != null && Collections.disjoint(quoted, onlyIfCarrying)) {
			return false;
		}
		if (apply) {
			// ERGO's act, not the customer's: an earlier "on hold" answer stays in the audit trail only
			open.responseStatus = ResponseStatus.WITHDRAWN;
			open.responseAt = Instant.now();
			open.responseByUserId = null;
			open.responseComment = null;
			all.stream().filter(i -> quoted.contains(i.id))
				.forEach(i -> i.status = ResponseStatus.WITHDRAWN.partStatus());
		}
		return true;
	}

	private void tellErgo(long rfqId, String detail) {
		notifier.send(NotificationKind.RFQ_CHANGED_BY_SUSPENSION, "rfq", rfqId, rfqs.numberOf(rfqId), detail,
				ERGO_ON_THE_RFQ);
	}

}
