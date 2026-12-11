package com.ergo.connect.ofp;

import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

import org.junit.jupiter.api.Test;

/**
 * Management's supplier performance (DT-017): an order is judged on time only against a committed dispatch date. One
 * nobody committed a date for is dispatched but neither on time nor late, so it cannot turn an early dispatch into 0%.
 */
class SupplierPerformanceTests extends OfpOrderSupport {

	@Test
	void onlyOrdersWithACommittedDispatchDateAreJudgedForOnTime() throws Exception {
		dispatched(); // no committed date
		long early = dispatched().id();
		long late = dispatched().id();
		jdbc.update("UPDATE orders SET committed_dispatch_date = actual_dispatch_date + 1 WHERE order_id = ?", early);
		jdbc.update("UPDATE orders SET committed_dispatch_date = actual_dispatch_date - 1 WHERE order_id = ?", late);

		String row = "$.supplierPerformance[?(@.supplierCompanyId == %d)].".formatted(supplierX);
		call(get("/api/dashboard"), ergoMgmt, null).andExpect(jsonPath(row + "dispatchedOrderCount", contains(3)))
			.andExpect(jsonPath(row + "datedDispatchCount", contains(2)))
			.andExpect(jsonPath(row + "onTimeDispatchedCount", contains(1)));
	}

}
