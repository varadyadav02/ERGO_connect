import { Paper, Table, TableBody, TableCell, TableContainer, TableHead, TableRow } from '@mui/material'
import { formatDate, formatDateTime } from '@/utils/date'

export interface AuditRow {
  at: string
  user: string | null
  role: string | null
  event: string
  field: string | null
  oldValue: string | null
  newValue: string | null
  reason: string | null
}

// values are stored as text: a date or a timestamp reads dd/mm/yyyy like every other date on screen
const shown = (value: string | null) =>
  value == null ? '—' : /^\d{4}-\d{2}-\d{2}$/.test(value) ? formatDate(value) : /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(value) ? formatDateTime(value) : value

const describe = (row: AuditRow) =>
  row.field ? `${row.field}: ${shown(row.oldValue)} → ${shown(row.newValue)}` : shown(row.newValue ?? row.oldValue ?? null).replace(/^—$/, '')

/** SRS §15.5 audit trail tab: date-time, user, role, action, change, reason. */
export function AuditTrail({ rows }: { rows: AuditRow[] }) {
  return (
    <TableContainer component={Paper} variant="outlined">
      <Table size="small">
        <TableHead>
          <TableRow>
            <TableCell>When</TableCell>
            <TableCell>Who</TableCell>
            <TableCell>Action</TableCell>
            <TableCell>Change</TableCell>
            <TableCell>Reason / comment</TableCell>
          </TableRow>
        </TableHead>
        <TableBody>
          {rows.map((row, index) => (
            <TableRow key={index}>
              <TableCell sx={{ whiteSpace: 'nowrap' }}>{formatDateTime(row.at)}</TableCell>
              <TableCell>
                {row.user ?? 'System'}
                {row.role && <div style={{ fontSize: 12, opacity: 0.7 }}>{row.role}</div>}
              </TableCell>
              <TableCell>{row.event}</TableCell>
              <TableCell sx={{ maxWidth: 420, wordBreak: 'break-word' }}>{describe(row)}</TableCell>
              <TableCell sx={{ maxWidth: 300, wordBreak: 'break-word' }}>{row.reason ?? ''}</TableCell>
            </TableRow>
          ))}
        </TableBody>
      </Table>
    </TableContainer>
  )
}
