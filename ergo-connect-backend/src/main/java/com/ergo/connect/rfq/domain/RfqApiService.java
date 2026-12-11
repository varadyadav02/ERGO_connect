package com.ergo.connect.rfq.domain;

import static com.ergo.connect.common.security.Role.CUSTOMER_KAM;
import static com.ergo.connect.common.security.Role.CUSTOMER_MANAGEMENT;
import static com.ergo.connect.common.security.Role.CUSTOMER_NPD;
import static com.ergo.connect.common.security.Role.CUSTOMER_QUALITY;
import static com.ergo.connect.common.security.Role.CUSTOMER_RFQ;
import static com.ergo.connect.common.security.Role.ERGO_ADMIN;
import static com.ergo.connect.common.security.Role.ERGO_KAM;
import static com.ergo.connect.common.security.Role.ERGO_MANAGEMENT;
import static com.ergo.connect.common.security.Role.ERGO_NPD;
import static com.ergo.connect.common.security.Role.ERGO_RFQ;
import static com.ergo.connect.rfq.domain.RfqStatus.CANCELLED;
import static com.ergo.connect.rfq.domain.RfqStatus.CLOSED;
import static com.ergo.connect.rfq.domain.RfqStatus.CUSTOMER_APPROVED;
import static com.ergo.connect.rfq.domain.RfqStatus.CUSTOMER_DECLINED;
import static com.ergo.connect.rfq.domain.RfqStatus.CUSTOMER_ON_HOLD;
import static com.ergo.connect.rfq.domain.RfqStatus.CUSTOMER_REVISION_REQUESTED;
import static com.ergo.connect.rfq.domain.RfqStatus.QUOTES_COMPLETE;
import static com.ergo.connect.rfq.domain.RfqStatus.QUOTES_PARTIAL;
import static com.ergo.connect.rfq.domain.RfqStatus.SENT_TO_CUSTOMER;
import static com.ergo.connect.rfq.domain.RfqStatus.SENT_TO_SUPPLIERS;
import static com.ergo.connect.rfq.domain.RfqStatus.UNDER_REVIEW;

import java.time.LocalDate;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.ergo.connect.common.exception.ApiException;
import com.ergo.connect.common.record.Awaiting;
import com.ergo.connect.common.security.CompanyType;
import com.ergo.connect.common.security.CurrentUser;
import com.ergo.connect.common.security.ModuleAccess.Module;
import com.ergo.connect.common.security.ModuleSwitch;
import com.ergo.connect.documents.api.DocumentStore;
import com.ergo.connect.documents.api.DocumentStore.DocumentInfo;
import com.ergo.connect.documents.api.DocumentStore.Visibility;
import com.ergo.connect.masterdata.api.Directory;
import com.ergo.connect.masterdata.api.Directory.CompanyRef;
import com.ergo.connect.masterdata.api.MasterDataApi;
import com.ergo.connect.masterdata.api.MasterDataApi.Named;
import com.ergo.connect.masterdata.api.MasterDataApi.Ref;
import com.ergo.connect.rfq.api.RfqApi;

@Service
@Transactional
class RfqApiService implements RfqApi {

	/** Parts can be sent to suppliers while ERGO reviews the RFQ and while it is out, until it is finished. */
	static final Set<RfqStatus> INVITING = EnumSet.of(UNDER_REVIEW, SENT_TO_SUPPLIERS, QUOTES_PARTIAL, QUOTES_COMPLETE,
			SENT_TO_CUSTOMER, CUSTOMER_ON_HOLD, CUSTOMER_REVISION_REQUESTED);

	/** What suppliers are told is "open": not closed or cancelled. The customer's decision on the RFQ never shows. */
	static final Set<RfqStatus> SUPPLIER_OPEN = EnumSet.of(SENT_TO_SUPPLIERS, QUOTES_PARTIAL, QUOTES_COMPLETE,
			SENT_TO_CUSTOMER, CUSTOMER_ON_HOLD, CUSTOMER_REVISION_REQUESTED, CUSTOMER_APPROVED, CUSTOMER_DECLINED);

	/** The RFQ is out: quote work on its parts is possible (each part's own status decides what). */
	static final Set<RfqStatus> QUOTING = EnumSet.of(SENT_TO_SUPPLIERS, QUOTES_PARTIAL, QUOTES_COMPLETE,
			SENT_TO_CUSTOMER, CUSTOMER_ON_HOLD, CUSTOMER_REVISION_REQUESTED);

	private final RfqRepository rfqs;

	private final RfqItemRepository items;

	private final RfqService rfqService;

	private final MasterDataApi masterData;

	private final DocumentStore documents;

	private final Directory directory;

	private final org.springframework.jdbc.core.JdbcTemplate jdbc;

	@jakarta.persistence.PersistenceContext
	private jakarta.persistence.EntityManager entityManager;

	RfqApiService(RfqRepository rfqs, RfqItemRepository items, RfqService rfqService, MasterDataApi masterData,
			DocumentStore documents, Directory directory, org.springframework.jdbc.core.JdbcTemplate jdbc) {
		this.jdbc = jdbc;
		this.rfqs = rfqs;
		this.items = items;
		this.rfqService = rfqService;
		this.masterData = masterData;
		this.documents = documents;
		this.directory = directory;
	}

	@Override
	@Transactional(readOnly = true)
	public RfqRef forErgo(long rfqId) {
		CurrentUser me = CurrentUser.get();
		if (me.companyType() != CompanyType.ERGO) {
			throw ApiException.notFound("RFQ");
		}
		ModuleSwitch.requireReadable(Module.RFQ);
		Rfq r = rfqService.visible(me, rfqId);
		// A read-only RFQ module offers no quoting work: every flag below is what lets the quotation module act.
		boolean open = ModuleSwitch.writable(Module.RFQ);
		return new RfqRef(r.id, r.number, r.supplierRef, r.customerCompanyId, r.currencyId, r.paymentTermId,
				open && INVITING.contains(r.status), open && QUOTING.contains(r.status),
				items.findByRfqIdOrderByLineNo(r.id).stream().map(RfqApiService::itemRef).toList());
	}

	private static ItemRef itemRef(RfqItem i) {
		return new ItemRef(i.id, i.lineNo, i.partNumber, i.revision, i.description,
				new Targets(i.targetToolingCost, i.targetPpapPiecePrice, i.targetProductionPiecePrice, i.moq,
						i.materialLeadTimeWeeks, i.toolingLeadTimeDays, i.sampleLeadTimeDays,
						i.productionLeadTimeDays));
	}

	@Override
	@Transactional(readOnly = true)
	public boolean visibleToCaller(long rfqId) {
		CurrentUser me = CurrentUser.get();
		if (me.companyType() == CompanyType.SUPPLIER || !ModuleSwitch.readable(Module.RFQ)) {
			return false;
		}
		return rfqService.inScope(me, rfqId);
	}

	@Override
	@Transactional(readOnly = true)
	public java.util.Optional<com.ergo.connect.common.record.RecordParties> partiesVisibleToCaller(long rfqId) {
		if (!visibleToCaller(rfqId)) {
			return java.util.Optional.empty();
		}
		return rfqs.findById(rfqId).map(r -> new com.ergo.connect.common.record.RecordParties(r.customerCompanyId, null));
	}

	@Override
	@Transactional(readOnly = true)
	public boolean replaceOpenForCaller(long rfqId) {
		return ModuleSwitch.writable(Module.RFQ) && rfqService.uploadOpen(CurrentUser.get(), rfqId);
	}

	@Override
	@Transactional(readOnly = true)
	public CustomerRfqRef forCustomer(long rfqId) {
		CurrentUser me = CurrentUser.get();
		if (me.companyType() != CompanyType.CUSTOMER) {
			throw ApiException.notFound("RFQ");
		}
		ModuleSwitch.requireReadable(Module.RFQ);
		Rfq r = rfqService.visible(me, rfqId);
		return new CustomerRfqRef(r.id, r.number, r.customerCompanyId,
				ModuleSwitch.writable(Module.RFQ) && (r.status == SENT_TO_CUSTOMER || r.status == CUSTOMER_ON_HOLD),
				items.findByRfqIdOrderByLineNo(r.id).stream()
					.map(i -> new CustomerItemRef(i.id, i.lineNo, i.partNumber, i.revision, i.description))
					.toList());
	}

	@Override
	@Transactional(readOnly = true)
	public String numberOf(long rfqId) {
		if (CurrentUser.get().companyType() != CompanyType.ERGO) {
			throw ApiException.notFound("RFQ"); // an external role reads its RFQ number only through forCustomer/forSupplierItem
		}
		ModuleSwitch.requireReadable(Module.RFQ);
		return rfqs.findById(rfqId).map(r -> r.number).orElseThrow(() -> ApiException.notFound("RFQ"));
	}

	@Override
	@Transactional(readOnly = true)
	public SupplierRfqItem forSupplierItem(long itemId) {
		SupplierRfqItem item = forSupplierItems(List.of(itemId)).get(itemId);
		if (item == null) {
			throw ApiException.notFound("RFQ");
		}
		return item;
	}

	@Override
	@Transactional(readOnly = true)
	public Map<Long, SupplierRfqItem> forSupplierItems(Collection<Long> itemIds) {
		if (itemIds.isEmpty() || !ModuleSwitch.readable(Module.RFQ)) {
			return Map.of();
		}
		boolean open = ModuleSwitch.writable(Module.RFQ);
		List<RfqItem> found = items.findByIdIn(itemIds);
		Map<Long, Rfq> owners = rfqs.findByIdIn(found.stream().map(i -> i.rfqId).collect(Collectors.toSet())).stream()
			.collect(Collectors.toMap(r -> r.id, Function.identity()));
		Map<Long, Named> materials = masterData.describe(Ref.MATERIAL,
				found.stream().map(i -> i.materialId).filter(Objects::nonNull).collect(Collectors.toSet()));
		Map<Long, Named> coatings = masterData.describe(Ref.COATING,
				found.stream().map(i -> i.coatingId).filter(Objects::nonNull).collect(Collectors.toSet()));
		return found.stream().collect(Collectors.toMap(i -> i.id, i -> {
			Rfq r = owners.get(i.rfqId);
			return new SupplierRfqItem(r.id, r.supplierRef, i.id, i.partNumber, i.revision, i.description, i.eau,
					i.netWeightKg, i.grossWeightKg, name(materials, i.materialId), i.materialSpec,
					name(coatings, i.coatingId), i.coatingSpec, open && SUPPLIER_OPEN.contains(r.status));
		}));
	}

	@Override
	@Transactional(readOnly = true)
	public Map<Long, SupplierItemRef> supplierItemRefs(Collection<Long> itemIds) {
		if (itemIds.isEmpty() || !ModuleSwitch.readable(Module.RFQ)) {
			return Map.of();
		}
		boolean open = ModuleSwitch.writable(Module.RFQ);
		List<RfqItem> found = items.findByIdIn(itemIds);
		Map<Long, Rfq> owners = rfqs.findByIdIn(found.stream().map(i -> i.rfqId).collect(Collectors.toSet())).stream()
			.collect(Collectors.toMap(r -> r.id, Function.identity()));
		return found.stream().collect(Collectors.toMap(i -> i.id, i -> {
			Rfq r = owners.get(i.rfqId);
			return new SupplierItemRef(i.id, r.supplierRef, i.partNumber, open && SUPPLIER_OPEN.contains(r.status));
		}));
	}

	@Override
	@Transactional(readOnly = true)
	public Set<Long> matchingItems(Collection<Long> itemIds, String needle) {
		if (itemIds.isEmpty() || !ModuleSwitch.readable(Module.RFQ)) {
			return Set.of();
		}
		String pattern = "%" + needle.toLowerCase(java.util.Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
		// A supplier searches by the neutral reference only: the real number carries the customer's prefix.
		String number = CurrentUser.get().companyType() == CompanyType.SUPPLIER ? "r.supplier_ref" : "r.rfq_number";
		return new java.util.HashSet<>(jdbc.queryForList("""
				SELECT i.rfq_item_id FROM rfq_items i JOIN rfqs r ON r.rfq_id = i.rfq_id
				WHERE i.rfq_item_id = ANY (?) AND (lower(%s) LIKE ? OR lower(i.part_number) LIKE ?
				OR lower(i.description) LIKE ?)""".formatted(number), Long.class, (Object) itemIds.toArray(Long[]::new), pattern,
				pattern, pattern));
	}

	@Override
	@Transactional(readOnly = true)
	public List<DocumentInfo> supplierDocuments(long rfqId, Collection<Long> itemIds) {
		if (itemIds.isEmpty() || !ModuleSwitch.readable(Module.RFQ)) {
			return List.of();
		}
		Set<Long> shared = new java.util.HashSet<>(jdbc.queryForList(
				"SELECT DISTINCT document_id FROM rfq_document_parts WHERE rfq_item_id = ANY (?)", Long.class,
				(Object) itemIds.toArray(Long[]::new)));
		return documents.list(RfqService.MODULE, rfqId).stream()
			.filter(d -> d.visibility() == Visibility.SUPPLIER || d.visibility() == Visibility.ALL)
			.filter(d -> shared.contains(d.id()))
			.toList();
	}

	@Override
	public void shareFilesWithSuppliers(long rfqId, Collection<Long> documentIds, Collection<Long> itemIds) {
		ModuleSwitch.requireWritable(Module.RFQ);
		rfqService.shareItemFiles(rfqId, documentIds, itemIds);
	}

	@Override
	public void distributing(long rfqId) {
		ModuleSwitch.requireWritable(Module.RFQ); // a read-only or hidden RFQ module is not changed by another module either
		Rfq rfq = rfqs.findById(rfqId).orElseThrow();
		if (!INVITING.contains(rfq.status)) {
			throw ApiException.conflict("Parts can be sent to suppliers once ERGO is reviewing the RFQ");
		}
		RfqService.requireDistributable(rfq, items.findByRfqIdOrderByLineNo(rfqId));
		if (rfq.status == UNDER_REVIEW) {
			rfq.status = SENT_TO_SUPPLIERS;
		}
	}

	/** What a customer's suspension ends (decision D6): everything not yet approved, declined, closed or cancelled. */
	static final Set<RfqStatus> UNFINISHED = EnumSet.complementOf(EnumSet.of(CUSTOMER_APPROVED, CUSTOMER_DECLINED, CLOSED,
			CANCELLED));

	@Override
	@Transactional(readOnly = true)
	public List<Long> unfinishedRfqsOf(long customerCompanyId) {
		if (!ModuleSwitch.readable(Module.RFQ)) {
			return List.of();
		}
		requireSuspending();
		return rfqs.findByCustomerCompanyIdOrderByIdDesc(customerCompanyId).stream()
			.filter(r -> UNFINISHED.contains(r.status))
			.map(r -> r.id)
			.sorted() // the order every suspension locks RFQs in
			.toList();
	}

	@Override
	public boolean endForSuspension(long rfqId, boolean partsApproved) {
		ModuleSwitch.requireWritable(Module.RFQ);
		requireSuspending();
		jdbc.queryForList("SELECT rfq_id FROM rfqs WHERE rfq_id = ? FOR UPDATE", Long.class, rfqId);
		Rfq rfq = rfqs.findById(rfqId).orElseThrow(() -> ApiException.notFound("RFQ"));
		entityManager.flush(); // as in quotationProgress: the copy loaded before the lock may be stale
		entityManager.refresh(rfq);
		if (!UNFINISHED.contains(rfq.status)) {
			return false;
		}
		rfq.status = partsApproved ? CUSTOMER_APPROVED : CANCELLED; // audited with the reason the caller bound
		return true;
	}

	/**
	 * Only ERGO Management itself decides a suspension, never a "Login as" view of it (CompanyService checks it; this
	 * keeps another caller from ending RFQs).
	 */
	private static void requireSuspending() {
		CurrentUser me = CurrentUser.get();
		if (me.role() != ERGO_MANAGEMENT || me.impersonated()) {
			throw ApiException.forbidden("Only a suspension decided by ERGO Management ends RFQs this way");
		}
	}

	/**
	 * Flow doc: each part has its own status; the RFQ's status summarises them. Decided parts (approved or rejected)
	 * count as done; while a quotation waits for the customer the RFQ is "sent to customer", then on hold, then
	 * correction required; otherwise it is "quotes in" once no part is unassigned or with a supplier.
	 */
	@Override
	public void quotationProgress(long rfqId, QuotationSummary s) {
		ModuleSwitch.requireWritable(Module.RFQ); // a read-only or hidden RFQ module is not changed by another module either
		jdbc.queryForList("SELECT rfq_id FROM rfqs WHERE rfq_id = ? FOR UPDATE", Long.class, rfqId); // one summary at a time
		Rfq rfq = rfqs.findById(rfqId).orElseThrow();
		// The copy loaded before the lock may predate a status another transaction committed while we waited for it;
		// unchanged-looking state would then never be written. Push our own changes, then re-read.
		entityManager.flush();
		entityManager.refresh(rfq);
		if (!QUOTING.contains(rfq.status)) {
			return;
		}
		rfq.status = derive(items.findByRfqIdOrderByLineNo(rfqId).size(), s);
	}

	static RfqStatus derive(int parts, QuotationSummary s) {
		int decided = s.approved() + s.rejected();
		int assigned = s.withSupplier() + s.underErgoReview() + s.accepted() + s.withCustomer() + s.onHold()
				+ s.correction() + decided;
		int unassigned = Math.max(0, parts - assigned);
		if (parts > 0 && decided == parts) {
			return s.approved() > 0 ? CUSTOMER_APPROVED : CUSTOMER_DECLINED;
		}
		if (s.withCustomer() > 0) {
			return SENT_TO_CUSTOMER;
		}
		if (s.onHold() > 0) {
			return CUSTOMER_ON_HOLD;
		}
		if (s.correction() > 0) {
			return CUSTOMER_REVISION_REQUESTED;
		}
		if (s.underErgoReview() + s.accepted() + decided + s.sentBack() == 0) {
			return SENT_TO_SUPPLIERS;
		}
		return s.withSupplier() + unassigned == 0 ? QUOTES_COMPLETE : QUOTES_PARTIAL;
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<ItemRef> itemForErgo(long itemId) {
		CurrentUser me = CurrentUser.get();
		if (me.companyType() != CompanyType.ERGO || !ModuleSwitch.readable(Module.RFQ)) {
			return Optional.empty();
		}
		return items.findById(itemId)
			.filter(i -> me.role() == ERGO_NPD || rfqService.inScope(me, i.rfqId))
			.map(RfqApiService::itemRef);
	}

	@Override
	@Transactional(readOnly = true)
	public List<CustomerPart> customerParts() {
		CurrentUser me = CurrentUser.get();
		if (me.companyType() != CompanyType.CUSTOMER || !ModuleSwitch.readable(Module.RFQ)) {
			return List.of();
		}
		// four columns in one query, not every RFQ and part as an entity (DT-021)
		return jdbc.query("""
				SELECT r.rfq_id, r.rfq_number, i.rfq_item_id, i.part_number FROM rfqs r JOIN rfq_items i ON i.rfq_id = r.rfq_id
				WHERE r.customer_company_id = ? AND r.status <> ALL (?) ORDER BY r.rfq_id, i.line_no""",
				(rs, n) -> new CustomerPart(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4)),
				me.companyId(), new String[] { CANCELLED.name(), CLOSED.name() });
	}

	/** CUSTOMER_APPROVED is excluded: an approved RFQ has nothing left to do in RFQ. */
	private static final Set<RfqStatus> DASHBOARD_EXCLUDED = EnumSet.of(CLOSED, CANCELLED, CUSTOMER_DECLINED,
			CUSTOMER_APPROVED);

	private static final String[] DASHBOARD_EXCLUDED_NAMES = DASHBOARD_EXCLUDED.stream().map(Enum::name).toArray(String[]::new);

	@Override
	@Transactional(readOnly = true)
	public List<RfqDashboardItem> dashboardItems() {
		if (!ModuleSwitch.readable(Module.RFQ)) {
			return List.of();
		}
		CurrentUser me = CurrentUser.get();
		Long[] scope = switch (me.role()) { // null = every customer
			case ERGO_ADMIN, ERGO_MANAGEMENT, ERGO_RFQ -> null;
			case ERGO_KAM -> directory.accountsOf(me.userId()).toArray(Long[]::new);
			case CUSTOMER_RFQ, CUSTOMER_KAM, CUSTOMER_MANAGEMENT, CUSTOMER_NPD, CUSTOMER_QUALITY -> new Long[] { me.companyId() };
			default -> new Long[0]; // suppliers (no invitation data here) and ERGO_NPD (dashboard-relevant RFQs are
									// CUSTOMER_APPROVED only, which DASHBOARD_EXCLUDED drops anyway)
		};
		if (scope != null && scope.length == 0) {
			return List.of();
		}
		// Every open RFQ in scope is read (the KPI counts need them), but only the columns the row shows, in SQL rather
		// than as entities: at 5,000 RFQs the entities made the dashboard the slowest call under load (DT-021).
		String where = " WHERE r.status <> ALL (?)" + (scope == null ? "" : " AND r.customer_company_id = ANY (?)");
		Object[] args = scope == null ? new Object[] { DASHBOARD_EXCLUDED_NAMES }
				: new Object[] { DASHBOARD_EXCLUDED_NAMES, scope };
		record Open(long id, String number, long customerId, RfqStatus status, LocalDate targetQuoteDate, String priority) {
		}
		List<Open> open = jdbc.query("SELECT r.rfq_id, r.rfq_number, r.customer_company_id, r.status, r.target_quote_date,"
				+ " r.priority FROM rfqs r" + where + " ORDER BY r.rfq_id DESC",
				(rs, n) -> new Open(rs.getLong(1), rs.getString(2), rs.getLong(3), RfqStatus.valueOf(rs.getString(4)),
						rs.getObject(5, LocalDate.class), rs.getString(6)),
				args);
		Map<Long, List<String>> parts = new java.util.HashMap<>();
		jdbc.query("SELECT i.rfq_id, i.part_number FROM rfq_items i JOIN rfqs r ON r.rfq_id = i.rfq_id" + where
				+ " ORDER BY i.rfq_id, i.line_no",
				(org.springframework.jdbc.core.RowCallbackHandler) rs -> parts
					.computeIfAbsent(rs.getLong(1), k -> new java.util.ArrayList<>())
					.add(rs.getString(2)),
				args);
		boolean ergo = me.companyType() == CompanyType.ERGO;
		Map<Long, CompanyRef> customers = ergo
				? directory.companies(open.stream().map(Open::customerId).collect(Collectors.toSet()))
				: Map.of();
		LocalDate today = LocalDate.now();
		return open.stream()
			.map(r -> new RfqDashboardItem(r.id(), r.number(), ergo ? companyName(customers, r.customerId()) : null,
					ergo ? r.status().name() : r.status().forCustomer().name(), ergo ? awaiting(r.status()) : null,
					r.targetQuoteDate(), r.targetQuoteDate() != null && r.targetQuoteDate().isBefore(today),
					r.priority(), parts.getOrDefault(r.id(), List.of())))
			.toList();
	}

	/** This module's own judgment call on whose turn it is to act (ARCHITECTURE.md §8, 2026-10-05 Phase 7c) - the
	 * SRS does not define it. Statuses in {@link #DASHBOARD_EXCLUDED} never reach here. */
	private static Awaiting awaiting(RfqStatus status) {
		return switch (status) {
			case DRAFT, SUBMITTED, UNDER_REVIEW, CLARIFICATION_REQUIRED, QUOTES_COMPLETE, CUSTOMER_REVISION_REQUESTED ->
				Awaiting.ERGO;
			case SENT_TO_SUPPLIERS, QUOTES_PARTIAL -> Awaiting.SUPPLIER;
			case SENT_TO_CUSTOMER, CUSTOMER_ON_HOLD -> Awaiting.CUSTOMER;
			default -> Awaiting.NONE;
		};
	}

	private static String companyName(Map<Long, CompanyRef> names, Long id) {
		CompanyRef ref = id == null ? null : names.get(id);
		return ref == null ? null : ref.name();
	}

	private static String name(Map<Long, Named> names, Long id) {
		Named named = id == null ? null : names.get(id);
		return named == null ? null : named.name();
	}

}
