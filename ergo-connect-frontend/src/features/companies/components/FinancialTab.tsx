import {
  Alert,
  Button,
  Dialog,
  DialogActions,
  DialogContent,
  DialogTitle,
  LinearProgress,
  Link,
  MenuItem,
  Paper,
  Stack,
  Table,
  TableBody,
  TableCell,
  TableContainer,
  TableHead,
  TableRow,
  TextField,
  Typography,
} from '@mui/material'
import { useState, type FormEvent } from 'react'
import { Facts } from '@/components/ui/Facts'
import { useConfirm } from '@/components/ui/useConfirm'
import { formatDate } from '@/utils/date'
import { saveObjectUrl } from '@/utils/download'
import { problemMessage } from '@/utils/problem'
import type { Company } from '../companiesApi'
import {
  BUSINESS_MODEL_LABELS,
  FINANCIAL_FILE_LABELS,
  useAddFinancialFileMutation,
  useDownloadFinancialFileMutation,
  useFinancialQuery,
  useRemoveFinancialFileMutation,
  type Financial,
  type FinancialFileKind,
} from '../services/financialApi'
import { FinancialDialog } from './FinancialDialog'

/** Shown only where the server lets the caller see it: ERGO Management and the person who registered the company. */
export function FinancialTab({ company }: { company: Company }) {
  const { currentData: data, isFetching, error } = useFinancialQuery(company.id)
  const [editing, setEditing] = useState(false)
  if (isFetching && !data) return <LinearProgress />
  if (!data) return <Alert severity="error">{problemMessage(error)}</Alert>
  const d = data.details
  const money = (amount: number | null, currencyId: number | null) =>
    amount == null ? '—' : `${currencyId == null ? '' : (data.currencies[currencyId] ?? '')} ${amount.toLocaleString('en-IN')}`
  const list = (items: string[]) => (items.length > 0 ? items.join('\n') : '—')

  return (
    <Stack spacing={2}>
      {data.editable && (
        <Button variant="outlined" onClick={() => setEditing(true)} sx={{ alignSelf: 'flex-end' }}>
          Edit financial
        </Button>
      )}
      <Facts
        title="Financial"
        note="Seen only by ERGO Management and the person who registered the company."
        facts={[
          ['Annual turnover', list(d.turnover.map((t) => `${t.year}: ${money(t.amount, t.currencyId)}`))],
          ['Payment terms', data.paymentTermName ?? '—'],
          ...(company.type === 'CUSTOMER'
            ? ([
                ['Approved credit limit', money(d.creditLimit, d.creditCurrencyId)],
                ['Credit period', d.creditDays == null ? '—' : `${d.creditDays} days`],
                ['Business model', d.businessModel ? BUSINESS_MODEL_LABELS[d.businessModel] : '—'],
              ] as [string, string][])
            : ([
                ['Main customers', list(d.mainCustomers.map((c) => `${c.name}: ${c.sharePercent} %`))],
                [
                  'Product liability insurance',
                  d.insured == null
                    ? '—'
                    : d.insured
                      ? `Yes: ${d.insurer ?? '—'}, cover ${money(d.insuranceCover, d.insuranceCurrencyId)}, valid until ${formatDate(d.insuranceValidUntil)}`
                      : 'No',
                ],
              ] as [string, string][])),
        ]}
      />
      <Files company={company} data={data} />
      {editing && <FinancialDialog company={company} current={data} onClose={() => setEditing(false)} />}
    </Stack>
  )
}

function Files({ company, data }: { company: Company; data: Financial }) {
  const [adding, setAdding] = useState(false)
  const [remove] = useRemoveFinancialFileMutation()
  const [download] = useDownloadFinancialFileMutation()
  const [failed, setFailed] = useState<unknown>(null)
  const [confirm, confirmDialog] = useConfirm()

  async function run(action: () => Promise<unknown>) {
    setFailed(null)
    await action().catch(setFailed)
  }

  return (
    <Stack spacing={1}>
      <Stack direction="row" sx={{ justifyContent: 'space-between', alignItems: 'center' }}>
        <Typography variant="h6" component="h2">
          Files
        </Typography>
        {data.editable && (
          <Button variant="outlined" onClick={() => setAdding(true)}>
            Add file
          </Button>
        )}
      </Stack>
      {failed != null && <Alert severity="error">{problemMessage(failed)}</Alert>}
      <TableContainer component={Paper} variant="outlined">
        <Table size="small">
          <TableHead>
            <TableRow>
              <TableCell>What</TableCell>
              <TableCell>File</TableCell>
              <TableCell>Added by</TableCell>
              {data.editable && <TableCell align="right">Actions</TableCell>}
            </TableRow>
          </TableHead>
          <TableBody>
            {data.files.map((f) => (
              <TableRow key={f.id}>
                <TableCell>{FINANCIAL_FILE_LABELS[f.kind]}</TableCell>
                <TableCell>
                  <Link
                    component="button"
                    type="button"
                    onClick={() => void run(async () => saveObjectUrl(await download({ companyId: company.id, fileId: f.id }).unwrap(), f.fileName))}
                  >
                    {f.fileName}
                  </Link>
                </TableCell>
                <TableCell>{f.addedBy}</TableCell>
                {data.editable && (
                  <TableCell align="right">
                    <Button
                      size="small"
                      color="error"
                      aria-label={`Remove ${f.fileName}`}
                      onClick={() =>
                        void run(async () => {
                          if (await confirm(`Remove ${f.fileName}? It stays in the records.`, 'Remove')) {
                            await remove({ companyId: company.id, fileId: f.id }).unwrap()
                          }
                        })
                      }
                    >
                      Remove
                    </Button>
                  </TableCell>
                )}
              </TableRow>
            ))}
            {data.files.length === 0 && (
              <TableRow>
                <TableCell colSpan={data.editable ? 4 : 3} sx={{ color: 'text.secondary' }}>
                  No files yet.
                </TableCell>
              </TableRow>
            )}
          </TableBody>
        </Table>
      </TableContainer>
      {adding && <AddFile company={company} onClose={() => setAdding(false)} />}
      {confirmDialog}
    </Stack>
  )
}

function AddFile({ company, onClose }: { company: Company; onClose: () => void }) {
  const [add, { isLoading, error }] = useAddFinancialFileMutation()
  const [kind, setKind] = useState<FinancialFileKind>('FINANCIAL_STATEMENT')
  const [file, setFile] = useState<File | null>(null)

  async function handleSubmit(event: FormEvent) {
    event.preventDefault()
    if (!file) return
    try {
      await add({ companyId: company.id, kind, file }).unwrap()
      onClose()
    } catch {
      // shown below
    }
  }

  return (
    <Dialog open onClose={onClose} fullWidth maxWidth="xs">
      <form onSubmit={handleSubmit}>
        <DialogTitle>Add a file</DialogTitle>
        <DialogContent sx={{ display: 'grid', gap: 2, pt: '8px !important' }}>
          <TextField select label="What" value={kind} onChange={(e) => setKind(e.target.value as FinancialFileKind)}>
            {Object.entries(FINANCIAL_FILE_LABELS).map(([value, label]) => (
              <MenuItem key={value} value={value}>
                {label}
              </MenuItem>
            ))}
          </TextField>
          <Button component="label" variant="outlined" sx={{ justifySelf: 'start' }}>
            Choose file
            <input hidden type="file" onChange={(e) => setFile(e.target.files?.[0] ?? null)} />
          </Button>
          <Typography variant="body2" color={file ? 'text.primary' : 'text.secondary'}>
            {file ? file.name : 'Required'}
          </Typography>
          {error && <Alert severity="error">{problemMessage(error)}</Alert>}
        </DialogContent>
        <DialogActions>
          <Button onClick={onClose}>Cancel</Button>
          <Button type="submit" variant="contained" loading={isLoading} disabled={!file}>
            Add file
          </Button>
        </DialogActions>
      </form>
    </Dialog>
  )
}
