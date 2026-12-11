import { Stack } from '@mui/material'
import { NPD_MINE_VIEW, OFP_VIEW, QUALITY_VIEW, QUOTATION_CUSTOMER_VIEW, RFQ_VIEW, useCan } from '@/features/permissions'
import type { CustomerDashboard } from '../dashboardApi'
import { NcrSection, NpdSection, OrderSection, PartStatusSection, RfqSection } from './sections'

/** SRS §12.5: every Customer role's own-company view. No supplier identity is ever shown here (the backend has
 * already scrubbed it from supplierName) and no awaitingMe/awaitingExternal tiles - those are functional-only.
 * A section shows only for a role that holds the module the server fills it from, so an empty one means "nothing
 * there", never "not yours to see" (DT-016). */
export function CustomerDashboardView({ view }: { view: CustomerDashboard }) {
  const can = {
    rfq: useCan(RFQ_VIEW),
    parts: useCan(QUOTATION_CUSTOMER_VIEW),
    projects: useCan(NPD_MINE_VIEW),
    orders: useCan(OFP_VIEW),
    ncrs: useCan(QUALITY_VIEW),
  }
  return (
    <Stack spacing={3}>
      {can.rfq && <RfqSection items={view.rfqItems} total={view.rfqTotal} viewAll="/rfqs" />}
      {can.parts && <PartStatusSection items={view.partItems} total={view.partTotal} viewAll="/rfqs" />}
      {can.projects && <NpdSection items={view.npdItems} total={view.npdTotal} viewAll="/npd/mine" />}
      {can.orders && <OrderSection items={view.orderItems} total={view.orderTotal} viewAll="/ofp" />}
      {can.ncrs && <NcrSection items={view.ncrItems} total={view.ncrTotal} viewAll="/quality/ncrs" />}
    </Stack>
  )
}
