import { useState } from 'react'
import { api, errorText, type Location, type Merchant, type Organization } from '../api'
import { useAuth } from '../auth'
import { t } from '../i18n'
import { ErrorBox, Field } from './Common'
import Modal from './Modal'

type MerchantDraft = {
  organizationId: number | ''
  mid: string
  name: string
  phone: string
  mcc: string
  currencyCode: string
  countryCode: string
  merchantType: string
  qsrLimit: string
  notes: string
}

/** Нов мърчант или редакция. Празно поле = изтриване на стойността. */
export function MerchantDialog({
  merchant,
  orgs,
  onClose,
  onSaved,
}: {
  merchant?: Merchant
  orgs: Organization[]
  onClose: () => void
  onSaved: (m: Merchant) => void
}) {
  const { me } = useAuth()
  const [d, setD] = useState<MerchantDraft>({
    organizationId: merchant?.organization.id ?? me?.organization.id ?? '',
    mid: merchant?.mid ?? '',
    name: merchant?.name ?? '',
    phone: merchant?.phone ?? '',
    mcc: merchant?.mcc ?? '',
    currencyCode: merchant?.currencyCode ?? '840',
    countryCode: merchant?.countryCode ?? '840',
    merchantType: merchant?.merchantType ?? '',
    qsrLimit: merchant?.qsrLimit != null ? String(merchant.qsrLimit) : '',
    notes: merchant?.notes ?? '',
  })
  // Мърчант с един обект: адресът и бонът са в същия формуляр (локацията не се показва отделно).
  const single = !merchant || merchant.locations.length <= 1
  const loc0 = merchant?.locations[0]
  const [addr, setAddr] = useState<AddressDraft>({
    address: loc0?.address ?? '',
    city: loc0?.city ?? '',
    state: loc0?.state ?? '',
    postalCode: loc0?.postalCode ?? '',
    timezone: loc0?.timezone ?? '',
    receiptLine1: loc0?.receiptLine1 ?? '',
    receiptLine2: loc0?.receiptLine2 ?? '',
  })
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const set = (k: keyof MerchantDraft) => (e: React.ChangeEvent<HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement>) =>
    setD({ ...d, [k]: e.target.value })
  const setA = (k: keyof AddressDraft) => (e: React.ChangeEvent<HTMLInputElement>) => setAddr({ ...addr, [k]: e.target.value })

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    const qsr = d.qsrLimit.trim() === '' ? null : Number(d.qsrLimit)
    if (qsr !== null && Number.isNaN(qsr)) {
      setError('QSR limit must be a number')
      setBusy(false)
      return
    }
    const body = {
      ...d,
      qsrLimit: qsr,
      organizationId: merchant ? undefined : d.organizationId || undefined,
      address: single ? addr : undefined,
    }
    try {
      const saved = merchant
        ? await api<Merchant>(`/merchants/${merchant.id}`, 'PATCH', body)
        : await api<Merchant>('/merchants', 'POST', body)
      onSaved(saved)
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={merchant ? `Edit ${merchant.name}` : 'New merchant'} onClose={onClose} wide>
      <form onSubmit={submit} className="stack">
        <div className="form-grid">
          {!merchant && orgs.length > 1 && (
            <Field label="Organization">
              <select value={d.organizationId} onChange={(e) => setD({ ...d, organizationId: Number(e.target.value) })} required>
                {orgs.map((o) => (
                  <option key={o.id} value={o.id}>
                    {o.name}
                  </option>
                ))}
              </select>
            </Field>
          )}
          <Field label="MID" hint="Merchant ID from the processor">
            <input value={d.mid} onChange={set('mid')} required autoFocus={!merchant} className="mono" />
          </Field>
          <Field label="Name" hint="Printed on the receipt">
            <input value={d.name} onChange={set('name')} required />
          </Field>
          <Field label="Phone">
            <input value={d.phone} onChange={set('phone')} />
          </Field>
          <Field label="MCC" hint="4 digits">
            <input value={d.mcc} onChange={set('mcc')} inputMode="numeric" maxLength={4} />
          </Field>
          <Field label="Currency code" hint="ISO 4217 numeric, 840 = USD">
            <input value={d.currencyCode} onChange={set('currencyCode')} inputMode="numeric" maxLength={3} />
          </Field>
          <Field label="Country code" hint="ISO 3166 numeric, 840 = USA">
            <input value={d.countryCode} onChange={set('countryCode')} inputMode="numeric" maxLength={3} />
          </Field>
          <Field label="Merchant type">
            <input value={d.merchantType} onChange={set('merchantType')} />
          </Field>
          <Field label="QSR limit" hint="No-signature limit">
            <input value={d.qsrLimit} onChange={set('qsrLimit')} inputMode="decimal" />
          </Field>
        </div>
        <Field label="Notes">
          <textarea value={d.notes} onChange={set('notes')} rows={2} />
        </Field>
        <h3>Address and receipt</h3>
        {single ? (
          <div className="form-grid">
            <Field label="Address">
              <input value={addr.address} onChange={setA('address')} />
            </Field>
            <Field label="City">
              <input value={addr.city} onChange={setA('city')} />
            </Field>
            <Field label="State / province">
              <input value={addr.state} onChange={setA('state')} />
            </Field>
            <Field label="Postal code">
              <input value={addr.postalCode} onChange={setA('postalCode')} />
            </Field>
            <Field label="Time zone" hint="IANA name, e.g. America/Denver">
              <input value={addr.timezone} onChange={setA('timezone')} list="tz-list-merchant" />
              <datalist id="tz-list-merchant">
                {TIMEZONES.map((z) => (
                  <option key={z} value={z} />
                ))}
              </datalist>
            </Field>
            <Field label="Receipt line 1">
              <input value={addr.receiptLine1} onChange={setA('receiptLine1')} maxLength={64} />
            </Field>
            <Field label="Receipt line 2">
              <input value={addr.receiptLine2} onChange={setA('receiptLine2')} maxLength={64} />
            </Field>
          </div>
        ) : (
          <p className="muted small">This merchant has {merchant?.locations.length} locations – edit the address and receipt of each location.</p>
        )}
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary" disabled={busy}>
            {t('common.save')}
          </button>
        </div>
      </form>
    </Modal>
  )
}

type AddressDraft = Record<'address' | 'city' | 'state' | 'postalCode' | 'timezone' | 'receiptLine1' | 'receiptLine2', string>

type LocationDraft = Record<'name' | 'address' | 'city' | 'state' | 'postalCode' | 'timezone' | 'receiptLine1' | 'receiptLine2', string>

const TIMEZONES = [
  'America/New_York',
  'America/Chicago',
  'America/Denver',
  'America/Phoenix',
  'America/Los_Angeles',
  'America/Anchorage',
  'Pacific/Honolulu',
  'America/Toronto',
  'America/Vancouver',
  'Europe/Sofia',
]

export function LocationDialog({
  merchantId,
  location,
  onClose,
  onSaved,
}: {
  merchantId: number
  location?: Location
  onClose: () => void
  onSaved: (m: Merchant) => void
}) {
  const [d, setD] = useState<LocationDraft>({
    name: location?.name ?? '',
    address: location?.address ?? '',
    city: location?.city ?? '',
    state: location?.state ?? '',
    postalCode: location?.postalCode ?? '',
    timezone: location?.timezone ?? '',
    receiptLine1: location?.receiptLine1 ?? '',
    receiptLine2: location?.receiptLine2 ?? '',
  })
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const set = (k: keyof LocationDraft) => (e: React.ChangeEvent<HTMLInputElement>) => setD({ ...d, [k]: e.target.value })

  const submit = async (e: React.FormEvent) => {
    e.preventDefault()
    setBusy(true)
    setError(null)
    try {
      const saved = location
        ? await api<Merchant>(`/locations/${location.id}`, 'PATCH', d)
        : await api<Merchant>(`/merchants/${merchantId}/locations`, 'POST', d)
      onSaved(saved)
    } catch (err) {
      setError(errorText(err))
      setBusy(false)
    }
  }

  return (
    <Modal title={location ? `Edit location ${location.name}` : 'New location'} onClose={onClose} wide>
      <form onSubmit={submit} className="stack">
        <div className="form-grid">
          <Field label="Name">
            <input value={d.name} onChange={set('name')} required autoFocus />
          </Field>
          <Field label="Address">
            <input value={d.address} onChange={set('address')} />
          </Field>
          <Field label="City">
            <input value={d.city} onChange={set('city')} />
          </Field>
          <Field label="State / province">
            <input value={d.state} onChange={set('state')} />
          </Field>
          <Field label="Postal code">
            <input value={d.postalCode} onChange={set('postalCode')} />
          </Field>
          <Field label="Time zone" hint="IANA name, e.g. America/Denver">
            <input value={d.timezone} onChange={set('timezone')} list="tz-list" />
            <datalist id="tz-list">
              {TIMEZONES.map((z) => (
                <option key={z} value={z} />
              ))}
            </datalist>
          </Field>
          <Field label="Receipt line 1">
            <input value={d.receiptLine1} onChange={set('receiptLine1')} maxLength={64} />
          </Field>
          <Field label="Receipt line 2">
            <input value={d.receiptLine2} onChange={set('receiptLine2')} maxLength={64} />
          </Field>
        </div>
        <ErrorBox error={error} />
        <div className="actions">
          <button type="button" onClick={onClose}>
            {t('common.cancel')}
          </button>
          <button type="submit" className="primary" disabled={busy}>
            {t('common.save')}
          </button>
        </div>
      </form>
    </Modal>
  )
}
