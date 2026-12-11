import { Alert, Button, Chip, LinearProgress, Link, Paper, Stack, Table, TableBody, TableCell, TableContainer, TableHead, TableRow, Typography } from '@mui/material'
import { useState } from 'react'
import { Facts } from '@/components/ui/Facts'
import { useConfirm } from '@/components/ui/useConfirm'
import { formatDate } from '@/utils/date'
import { saveObjectUrl } from '@/utils/download'
import { problemMessage } from '@/utils/problem'
import type { Company } from '../companiesApi'
import {
  FILE_KIND_LABELS,
  useDownloadRegistrationFileMutation,
  useRegistrationQuery,
  useRemoveRegistrationFileMutation,
  type FileKind,
  type Registration,
} from '../services/registrationApi'
import { RegistrationDialog } from './RegistrationDialog'
import { RegistrationFileDialog } from './RegistrationFileDialog'

export type RegistrationTab = 'process' | 'quality' | 'compliance'

/** The files each tab holds; the ones a customer does not have are left out for customers. */
const TAB_FILES: Record<RegistrationTab, FileKind[]> = {
  process: ['MACHINE_LIST'],
  quality: ['CERTIFICATE', 'QUALITY_MANUAL'],
  compliance: ['NDA', 'REGISTRATION_CERTIFICATE', 'ENVIRONMENTAL_DECLARATION', 'CODE_OF_CONDUCT'],
}
const SUPPLIER_ONLY: FileKind[] = ['MACHINE_LIST', 'ENVIRONMENTAL_DECLARATION', 'CODE_OF_CONDUCT']

/** ERGO-internal: shown only where the server lets the caller see the company's audit reports. */
export function RegistrationTabs({ company, tab }: { company: Company; tab: RegistrationTab }) {
  const { currentData: data, isFetching, error } = useRegistrationQuery(company.id)
  const [editing, setEditing] = useState(false)
  if (isFetching && !data) return <LinearProgress />
  if (!data) return <Alert severity="error">{problemMessage(error)}</Alert>
  const kinds = TAB_FILES[tab].filter((kind) => company.type === 'SUPPLIER' || !SUPPLIER_ONLY.includes(kind))

  return (
    <Stack spacing={2}>
      {data.editable && (
        <Button variant="outlined" onClick={() => setEditing(true)} sx={{ alignSelf: 'flex-end' }}>
          Edit {tab}
        </Button>
      )}
      <TabFacts company={company} tab={tab} data={data} />
      {kinds.length > 0 && <Files company={company} data={data} kinds={kinds} />}
      {editing && <RegistrationDialog company={company} tab={tab} current={data} onClose={() => setEditing(false)} />}
    </Stack>
  )
}

function TabFacts({ company, tab, data }: { company: Company; tab: RegistrationTab; data: Registration }) {
  const d = data.details
  const supplier = company.type === 'SUPPLIER'
  const list = (items: string[]) => (items.length > 0 ? items.join('\n') : '—')
  const named = (ids: number[], names: Record<number, string>) => list(ids.map((id) => names[id] ?? String(id)))

  if (tab === 'compliance') {
    return (
      <Facts
        title="Compliance"
        facts={[
          ['MSME / Udyam', d.msme == null ? '—' : d.msme ? `Yes${d.msmeNumber ? `, ${d.msmeNumber}` : ''}` : 'No'],
          ['Import-export code', d.iecCode ?? '—'],
        ]}
      />
    )
  }
  if (tab === 'quality') {
    return (
      <Facts
        title="Quality"
        facts={[
          ['Certificates', d.noCertificates ? 'None' : data.files.some((f) => f.kind === 'CERTIFICATE') ? 'Listed below' : '—'],
          ...(supplier
            ? ([
                ['Inspection equipment', d.inspectionEquipment ?? '—'],
                ['PPAP levels', d.noPpap ? 'None' : d.ppapLevels.length > 0 ? d.ppapLevels.join(', ') : '—'],
                ['Rejection rate', d.noQualityFigures ? 'Not available' : d.rejectionPpm == null ? '—' : `${d.rejectionPpm} PPM`],
                ['On-time delivery', d.noQualityFigures ? 'Not available' : d.onTimePercent == null ? '—' : `${d.onTimePercent} %`],
              ] as [string, string][])
            : []),
        ]}
      />
    )
  }
  if (!supplier) {
    return (
      <Facts
        title="Process"
        facts={[
          ['Products and parts they buy', d.productsBought ?? '—'],
          ['Expected yearly volume', d.yearlyVolume ?? '—'],
        ]}
      />
    )
  }
  return (
    <Facts
      title="Process"
      facts={[
        ['Manufacturing processes', named(d.processIds, data.names.processes)],
        ['Subcontracted processes', d.noSubcontracting ? 'None' : named(d.subcontractedProcessIds, data.names.processes)],
        ['Materials', named(d.materialIds, data.names.materials)],
        ['Coatings', list(d.coatings.map((c) => `${data.names.coatings[c.coatingId] ?? c.coatingId} (${c.outsourced ? 'outsourced' : 'in house'})`))],
        ['Factories', list(d.factories.map((f) => [f.name, f.address, f.city, f.country].filter(Boolean).join(', ')))],
        ['Machines', list(d.machines.map((m) => `${m.quantity} × ${[m.machine, m.make, m.capacity].filter(Boolean).join(', ')}`))],
        ['Shifts per day', d.shiftsPerDay ?? '—'],
        ['Spare capacity', d.spareCapacity ?? '—'],
        ['Part size', d.partSizeRange ?? '—'],
        ['Part weight', d.partWeightRange ?? '—'],
      ]}
    />
  )
}

function Files({ company, data, kinds }: { company: Company; data: Registration; kinds: FileKind[] }) {
  const [adding, setAdding] = useState(false)
  const [remove] = useRemoveRegistrationFileMutation()
  const [download] = useDownloadRegistrationFileMutation()
  const [failed, setFailed] = useState<unknown>(null)
  const [confirm, confirmDialog] = useConfirm()
  const files = data.files.filter((f) => kinds.includes(f.kind))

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
              <TableCell>Details</TableCell>
              <TableCell>File</TableCell>
              <TableCell>Added by</TableCell>
              {data.editable && <TableCell align="right">Actions</TableCell>}
            </TableRow>
          </TableHead>
          <TableBody>
            {files.map((f) => (
              <TableRow key={f.id}>
                <TableCell>{f.certificateType ?? FILE_KIND_LABELS[f.kind]}</TableCell>
                <TableCell sx={f.expired ? { color: 'error.main' } : undefined}>
                  {f.kind === 'CERTIFICATE' && (
                    <>
                      {f.certificateNo}, issued by {f.issuedBy}, valid until {formatDate(f.validUntil)}{' '}
                      {f.expired && <Chip size="small" color="error" label="Expired" />}
                    </>
                  )}
                  {f.signedOn && `Signed ${formatDate(f.signedOn)}`}
                </TableCell>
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
                          if (await confirm(`Remove ${f.fileName}? It stays in the records but no longer counts.`, 'Remove')) {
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
            {files.length === 0 && (
              <TableRow>
                <TableCell colSpan={data.editable ? 5 : 4} sx={{ color: 'text.secondary' }}>
                  No files yet.
                </TableCell>
              </TableRow>
            )}
          </TableBody>
        </Table>
      </TableContainer>
      {adding && <RegistrationFileDialog company={company} kinds={kinds} onClose={() => setAdding(false)} />}
      {confirmDialog}
    </Stack>
  )
}
