# Electricity billing design

## Scope and decisions

- An owner or an accepted co-worker can create a monthly electricity bill for a
  room in an authorized property. An owner invites an existing app user by
  phone, selects the properties they can access, and can revoke access. The
  invitee must accept before accessing billing. Co-worker access is limited to
  electricity billing, not other owner functions.
- A bill has a calendar month, due date, and either a manually entered total
  or previous and current meter readings and a per-unit rate. Calculated
  amounts are in INR and rounded to paise. Prevent duplicate bills for the
  same room and month.
- The owner enters each resident's actual occupancy dates for each bill. The
  current booking model does not reliably record historical actual check-in and
  checkout dates, so planned dates and status-change times must not be silently
  treated as actual occupancy.
- Provide a daily-occupancy prorated suggestion and allow custom final shares.
  Split each occupied day's weight equally among that day's residents, add each
  resident's weights, then normalize the weights so the complete bill is
  allocated even when the room had vacant days. Round deterministically to
  paise so suggestions sum exactly to the total. Require final shares to sum to
  the bill total.
- Block publication when a listed resident is an unlinked walk-in: the current
  system cannot create that resident's online invoice. Report the blocker
  explicitly; do not identify or link a resident by phone alone. The operator
  must confirm that the roster is complete; missing historical occupancy data
  prevents independently detecting an omitted resident.
- Publish one existing-system invoice per positive resident share, labelled electricity
  with property, room and billing month. The owner and residents can view the
  bill, allocations and payment status. EB payments do not incur the 5% rent
  commission. Existing payment integrations remain in test mode.
- Send each affected resident an inbox notification at publication and unpaid
  reminders three days before and on the due date. Use the existing opt-in push
  delivery mechanism where configured. Notifications must be idempotent and
  avoid sensitive lock-screen content.
- Allow correction of a published bill only before any payment has been
  recorded against any of its invoices. Notify affected residents of the
  change. Conservatively block editing after any payment order or checkout has
  been created, including cancelled sessions, because a gateway payment may
  still arrive. Do not change a payable amount underneath an external payment.

## Data and access

Add property-scoped co-worker invitations with explicit pending, accepted and
revoked states. Check authorization on every billing API request against current
owner or accepted property access, not a client-provided role or property list.
An invite or its acceptance does not grant ordinary owner privileges. Restrict
invite acceptance to the intended authenticated user and permit owner
revocation.

Store electricity bills separately from resident invoice allocations. Preserve
the meter input, calculation mode, total, month, due date, occupancy dates,
suggested and final shares, creator, timestamps and correction history. Each
allocation links to a resident, room booking and invoice. Use database
constraints for uniqueness, valid monetary values, and referential integrity.
Validate occupancy intervals within the billing month, prevent overlapping
occupants for the same bed and require each booking to belong to the room.
A room with no billed residents cannot be published.

Use database transactions and row locks to serialize publish, edit and payment
creation. Atomically create or update all shares, invoices and notifications;
never publish a partially allocated bill. Before edits, lock all related
invoices and check both payment gateways for recorded payments and any
unresolved payment orders. Treat external payment state conservatively: if a
checkout cannot be safely reconciled or cancelled, require resolution first.
Keep an audit trail rather than silently deleting financial records.

## Application flows

1. Owner manages co-worker invitations and property access.
2. Owner or accepted co-worker chooses a property, room and month, enters bill
   inputs and due date, identifies residents and enters occupancy dates.
3. App shows the prorated suggestions and any blockers; the operator edits
   shares and reviews the final total before publishing.
4. Residents see their own electricity invoice and breakdown in the customer
   app and receive notifications. Existing checkout and receipt flows must
   identify electricity separately from rent.
5. Authorized staff can review unpaid bills and their payment states, and
   correct a bill only when payment safety checks permit it.

The existing rent reminder job must exclude electricity invoices; EB reminders
must use their own schedule. Both Stripe and Razorpay test payment processing,
refund/settlement accounting, owner totals and receipts must distinguish EB
from rent to prevent rent commission or misleading labels.

## Verification

Cover daily splits with overlaps, move-ins, move-outs, vacant days and paise
rounding; manual overrides and validation; duplicate billing; missing and
unlinked residents; property and invitation authorization and revocation;
concurrent publish/edit/payment; both payment processors and zero EB
commission; reminder timing and idempotency; and customer visibility and
notification delivery. Verify migrations on an isolated database and test
existing rent flows unchanged. Device push and real payment gateways require
separate configured end-to-end testing.
