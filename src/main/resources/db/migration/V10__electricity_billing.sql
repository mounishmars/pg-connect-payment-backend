ALTER TABLE rent_invoices ADD COLUMN invoice_type VARCHAR(20) NOT NULL DEFAULT 'RENT'
  CHECK (invoice_type IN ('RENT','ELECTRICITY'));
ALTER TABLE rent_invoices ADD COLUMN electricity_room_id UUID REFERENCES rooms(id);
ALTER TABLE rent_invoices ADD COLUMN electricity_billing_month DATE;
ALTER TABLE rent_invoices ADD CONSTRAINT electricity_invoice_details CHECK (
  (invoice_type='RENT' AND electricity_room_id IS NULL AND electricity_billing_month IS NULL)
  OR (invoice_type='ELECTRICITY' AND electricity_room_id IS NOT NULL AND electricity_billing_month IS NOT NULL
      AND date_part('day',electricity_billing_month)=1)
);

CREATE TABLE electricity_coworker_invitations (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  property_id UUID NOT NULL REFERENCES properties(id),
  invitee_user_id UUID NOT NULL REFERENCES users(id),
  invited_by UUID NOT NULL REFERENCES users(id),
  status VARCHAR(20) NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING','ACCEPTED','DECLINED','REVOKED')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX electricity_one_active_invitation
  ON electricity_coworker_invitations(property_id,invitee_user_id)
  WHERE status IN ('PENDING','ACCEPTED');

CREATE TABLE electricity_bills (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  room_id UUID NOT NULL REFERENCES rooms(id),
  billing_month DATE NOT NULL CHECK (date_part('day',billing_month)=1),
  due_date DATE NOT NULL,
  input_mode VARCHAR(20) NOT NULL CHECK (input_mode IN ('MANUAL','METER')),
  previous_reading NUMERIC(14,3),
  current_reading NUMERIC(14,3),
  unit_rate NUMERIC(14,3),
  total_amount NUMERIC(14,2) NOT NULL CHECK (total_amount>0),
  version INTEGER NOT NULL DEFAULT 1 CHECK (version>0),
  created_by UUID NOT NULL REFERENCES users(id),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE(room_id,billing_month),
  CHECK ((input_mode='MANUAL' AND previous_reading IS NULL AND current_reading IS NULL AND unit_rate IS NULL)
     OR (input_mode='METER' AND previous_reading IS NOT NULL AND current_reading IS NOT NULL
         AND unit_rate IS NOT NULL AND previous_reading>=0 AND current_reading>=previous_reading AND unit_rate>0))
);
CREATE TABLE electricity_allocations (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  bill_id UUID NOT NULL REFERENCES electricity_bills(id),
  resident_user_id UUID NOT NULL REFERENCES users(id),
  invoice_id UUID REFERENCES rent_invoices(id),
  suggested_amount NUMERIC(14,2) NOT NULL CHECK (suggested_amount>=0),
  amount NUMERIC(14,2) NOT NULL CHECK (amount>=0),
  UNIQUE(bill_id,resident_user_id),
  UNIQUE(invoice_id),
  CHECK ((amount=0 AND invoice_id IS NULL) OR (amount>0 AND invoice_id IS NOT NULL))
);
CREATE TABLE electricity_occupancies (
  bill_id UUID NOT NULL REFERENCES electricity_bills(id),
  booking_id UUID NOT NULL REFERENCES bookings(id),
  resident_user_id UUID NOT NULL REFERENCES users(id),
  starts_on DATE NOT NULL,
  ends_on DATE NOT NULL CHECK (ends_on>=starts_on),
  PRIMARY KEY(bill_id,booking_id)
);
CREATE TABLE electricity_bill_revisions (
  bill_id UUID NOT NULL REFERENCES electricity_bills(id),
  version INTEGER NOT NULL,
  changed_by UUID NOT NULL REFERENCES users(id),
  snapshot JSONB NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY(bill_id,version)
);
