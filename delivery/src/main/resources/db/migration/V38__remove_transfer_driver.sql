-- Remove the transfer-driver role: the network delivers parcels directly to the contracted
-- station. Custody stays with the network while in transit and passes to the station only when
-- the station leader signs for receipt. Historical driver references are kept as audit history.

-- Station-transfer authorizations no longer name an authorized worker.
ALTER TABLE parcel_authorization MODIFY COLUMN authorized_worker_id BIGINT NULL;
UPDATE parcel_authorization SET authorized_worker_id = NULL WHERE kind = 'STATION_TRANSFER';

-- Current exception responsibility no longer points at a driver worker.
UPDATE parcel_exception SET responsible_worker_id = NULL
    WHERE responsible_worker_id IN (SELECT id FROM worker_profile WHERE kind = 'TRANSFER_DRIVER');

-- Batches and checks no longer carry driver columns.
ALTER TABLE transfer_batch DROP FOREIGN KEY fk_transfer_batch_driver;
ALTER TABLE transfer_batch DROP COLUMN driver_id;
ALTER TABLE transfer_check DROP COLUMN driver_confirmed_at;

-- Driver accounts can no longer sign in. Profiles and past custody/operation rows are retained
-- as historical reference, so the legacy kind/role enums stay tolerated by the check constraints.
UPDATE employee_account SET status = 'DISABLED', session_version = session_version + 1
    WHERE role_code = 'NETWORK_TRANSFER_DRIVER';