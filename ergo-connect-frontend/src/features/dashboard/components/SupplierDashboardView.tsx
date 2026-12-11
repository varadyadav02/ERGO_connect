import { Stack } from '@mui/material'
import { NPD_MINE_VIEW, OFP_VIEW, QUALITY_VIEW, SUPPLIER_QUOTE_ACT, useCan } from '@/features/permissions'
import type { SupplierDashboard } from '../dashboardApi'
import { NcrSection, NpdSection, OrderSection, QuoteSection } from './sections'

/** SRS §12.5: every Supplier role's own-company view. A supplier never sees the customer (nor another supplier): the
 * server sends customerName, supplierName and awaiting as null on every row, so those columns never appear here.
 * A section shows only for a role that holds the module the server fills it from (DT-016). */
export function SupplierDashboardView({ view }: { view: SupplierDashboard }) {
  const can = {
    quotes: useCan(SUPPLIER_QUOTE_ACT),
    projects: useCan(NPD_MINE_VIEW),
    orders: useCan(OFP_VIEW),
    ncrs: useCan(QUALITY_VIEW),
  }
  return (
    <Stack spacing={3}>
      {can.quotes && <QuoteSection items={view.quoteItems} total={view.quoteTotal} viewAll="/quotes" />}
      {can.projects && <NpdSection items={view.npdItems} total={view.npdTotal} viewAll="/npd/mine" />}
      {can.orders && <OrderSection items={view.orderItems} total={view.orderTotal} viewAll="/ofp" />}
      {can.ncrs && <NcrSection items={view.ncrItems} total={view.ncrTotal} viewAll="/quality/ncrs" />}
    </Stack>
  )
}
