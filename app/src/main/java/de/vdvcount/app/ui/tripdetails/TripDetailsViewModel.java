package de.vdvcount.app.ui.tripdetails;

import android.location.Location;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import java.util.Date;
import java.util.List;

import de.vdvcount.app.common.CountingType;
import de.vdvcount.app.common.LocationService;
import de.vdvcount.app.common.Logging;
import de.vdvcount.app.common.Status;
import de.vdvcount.app.filesystem.FilesystemRepository;
import de.vdvcount.app.model.CountedTrip;
import de.vdvcount.app.model.CountingSequence;
import de.vdvcount.app.model.PassengerCountingEvent;
import de.vdvcount.app.model.Trip;
import de.vdvcount.app.model.WayPoint;
import de.vdvcount.app.remote.RemoteRepository;

public class TripDetailsViewModel extends ViewModel {

    private MutableLiveData<TripDetailsFragment.State> state;
    private MutableLiveData<CountedTrip> countedTrip;

    // hold a code for the last tried action
    // this is used in the method retryLastAction()
    private int lastActionCode = 0;

    public TripDetailsViewModel() {
        this.state = new MutableLiveData<>(TripDetailsFragment.State.READY);
        this.countedTrip = new MutableLiveData<>();
    }

    public LiveData<TripDetailsFragment.State> getState() {
        return this.state;
    }

    public LiveData<CountedTrip> getCountedTrip() {
        return this.countedTrip;
    }

    public void startCountedTrip(int tripId, String vehicleId, int vehicleNumDoors, int startStopSequence, String countingType) {
        Runnable runnable = () -> {
            this.internalStartCountedTrip(tripId, vehicleId, vehicleNumDoors, startStopSequence, countingType);
        };

        Thread thread = new Thread(runnable);
        thread.start();
    }

    public void loadCountedTrip() {
        Runnable runnable = () -> {
            FilesystemRepository repository = FilesystemRepository.getInstance();
            try {
                CountedTrip countedTrip = repository.loadCountedTrip();
                this.countedTrip.postValue(countedTrip);
            } catch (RuntimeException e) {
                this.state.postValue(TripDetailsFragment.State.SYSTEM_ERROR);
            }
        };

        Thread thread = new Thread(runnable);
        thread.start();
    }

    public void cancelCountedTrip() {
        Runnable runnable = () -> {
            FilesystemRepository filesystemRepository = FilesystemRepository.getInstance();
            filesystemRepository.cancelCountedTrip();

            Status.setString(Status.STATUS, Status.Values.READY);
            Status.setInt(Status.CURRENT_TRIP_ID, -1);
            Status.setInt(Status.CURRENT_START_STOP_SEQUENCE, -1);
            Status.setString(Status.CURRENT_VEHICLE_ID, "");
            Status.setInt(Status.CURRENT_VEHICLE_NUM_DOORS, -1);
            Status.setString(Status.CURRENT_COUNTING_TYPE, null);
        };

        Thread thread = new Thread(runnable);
        thread.start();
    }

    public void closeCountedTripAndLoadNextTrip(String countingType) {
        Runnable runnable = () -> {
            // check whether we have a counted trip at all and the counted trip has a next trip ID set
            if (this.countedTrip.getValue() == null || this.countedTrip.getValue().getNextTripId() == 0) {
                return;
            }

            this.state.postValue(TripDetailsFragment.State.LOADING);

            // keep track of the last action we are trying to perform...
            this.lastActionCode = 1;

            // load all required status variables
            String vehicleId = Status.getString(Status.CURRENT_VEHICLE_ID, null);
            int vehicleNumDoors = Status.getInt(Status.CURRENT_VEHICLE_NUM_DOORS, -1);
            String[] countedDoorIds = Status.getStringArray(Status.CURRENT_COUNTED_DOOR_IDS, new String[] {});

            // 1st step: close counted trip object by modifying the last PCE object
            // see comments below for documentation
            FilesystemRepository filesystemRepository = FilesystemRepository.getInstance();
            CountedTrip lastCountedTrip = null;

            try {
                lastCountedTrip = filesystemRepository.loadCountedTrip();
            } catch (RuntimeException e) {
                this.state.postValue(TripDetailsFragment.State.SYSTEM_ERROR);
                return;
            }

            // extract last PCE and modify it to show up as connected PCE
            // keep a copy of the PCE in order to modify it a second time when generating the new trip
            PassengerCountingEvent lastPassengerCountingEvent = lastCountedTrip.getLastPce();
            Status.setString(Status.LAST_PCE, lastPassengerCountingEvent != null ? lastPassengerCountingEvent.serialize() : null);

            if (lastPassengerCountingEvent != null) {
                for (CountingSequence cs : lastPassengerCountingEvent.getCountingSequences()) {
                    cs.setIn(0);

                    // see #57, PCEs with stayInVehicle flag should be cut-off at the half of their duration
                    // this is done on CS level, because start and end timestamps are stored for each CS
                    Date startTimestamp = cs.getCountBeginTimestamp();
                    Date endTimestamp = cs.getCountEndTimestamp();

                    long midpoint = (startTimestamp.getTime() + endTimestamp.getTime()) / 2;
                    Date updatedEndDate = new Date(midpoint);
                    cs.setCountEndTimestamp(updatedEndDate);
                }
            }

            // finally post the current trip object to the server
            RemoteRepository remoteRepository = RemoteRepository.getInstance();
            if (remoteRepository.postResults(lastCountedTrip)) {
                filesystemRepository.closeCountedTrip();
                vehicleNumDoors = lastCountedTrip.getVehicleNumDoors();

                // update status variables
                // set CURRENT_TRIP_ID in order to keep track of which
                // SHOULD be the next trip. In case of a retry, this variable is loaded again
                // in retryLastAction() and is responsible for loading the correct next trip
                Status.setInt(Status.CURRENT_TRIP_ID, lastCountedTrip.getNextTripId());

                Status.setString(Status.LAST_VEHICLE_ID, vehicleId);
                Status.setInt(Status.LAST_VEHICLE_NUM_DOORS, vehicleNumDoors);
                Status.setStringArray(Status.LAST_COUNTED_DOOR_IDS, countedDoorIds);
                Status.setString(Status.LAST_COUNTING_TYPE, countingType);
                Status.setBoolean(Status.STAY_IN_VEHICLE, true);

                // performing next action now...
                this.lastActionCode = 0;

                // load next trip here ...
                this.internalStartCountedTrip(
                        lastCountedTrip.getNextTripId(),
                        vehicleId,
                        vehicleNumDoors,
                        0,
                        countingType
                );
            } else {
                this.state.postValue(TripDetailsFragment.State.ERROR);
            }
        };

        Thread thread = new Thread(runnable);
        thread.start();
    }

    public void addRunThroughPassengerCountingEvent(int stopSequence) {
        Logging.i(this.getClass().getName(), "Adding run-through PCE");

        Runnable runnable = () -> {
            this.state.postValue(TripDetailsFragment.State.LOADING);

            FilesystemRepository repository = FilesystemRepository.getInstance();
            CountedTrip countedTrip = null;

            try {
                countedTrip = repository.loadCountedTrip();
            } catch (RuntimeException e) {
                this.state.postValue(TripDetailsFragment.State.SYSTEM_ERROR);
                return;
            }

            Location location = LocationService.getInstance().requestCurrentLocation();
            Date timestamp = new Date();

            CountingSequence countingSequence = new CountingSequence();
            countingSequence.setDoorId("0");
            countingSequence.setCountingAreaId("1");
            countingSequence.setObjectClass("Adult");
            countingSequence.setCountBeginTimestamp(timestamp);
            countingSequence.setCountEndTimestamp(timestamp);

            PassengerCountingEvent pce = new PassengerCountingEvent();
            pce.setCountingSequences(List.of(countingSequence));

            if (location != null) {
                pce.setLatitude(location.getLatitude());
                pce.setLongitude(location.getLongitude());
            } else {
                Logging.w(this.getClass().getName(), "Location object is null, no location assigned with this PCE");
            }

            countedTrip.getCountedStopTimes().get(stopSequence - 1).getPassengerCountingEvents().add(pce);

            repository.updateCountedTrip(countedTrip);

            this.countedTrip.postValue(countedTrip);
            this.state.postValue(TripDetailsFragment.State.READY);
        };

        Thread thread = new Thread(runnable);
        thread.start();
    }

    public void addWayPoint(Location location) {
        final WayPoint wayPoint = new WayPoint();
        wayPoint.setLatitude(location.getLatitude());
        wayPoint.setLongitude(location.getLongitude());
        wayPoint.setTimestamp(new Date());

        Runnable runnable = () -> {
            FilesystemRepository repository = FilesystemRepository.getInstance();
            CountedTrip countedTrip = null;

            try {
                countedTrip = repository.loadCountedTrip();
            } catch (RuntimeException e) {
                this.state.postValue(TripDetailsFragment.State.SYSTEM_ERROR);
                return;
            }

            // the LocationService may be started before the initial request for the counted trip
            // is proceeded. This would result in a NullReferenceException ...
            if (countedTrip != null) {
                countedTrip.getWayPoints().add(wayPoint);
                repository.updateCountedTrip(countedTrip);
            }
        };

        Thread thread = new Thread(runnable);
        thread.start();
    }

    public void retryLastAction()
    {
        if (this.lastActionCode == 0) {
            this.startCountedTrip(
                    Status.getInt(Status.CURRENT_TRIP_ID, -1),
                    Status.getString(Status.CURRENT_VEHICLE_ID, ""),
                    Status.getInt(Status.CURRENT_VEHICLE_NUM_DOORS, -1),
                    Status.getInt(Status.CURRENT_START_STOP_SEQUENCE, -1),
                    Status.getString(Status.CURRENT_COUNTING_TYPE, null)
            );
        }
        else if (this.lastActionCode == 1) {
            this.closeCountedTripAndLoadNextTrip(Status.getString(Status.CURRENT_COUNTING_TYPE, null));
        }
    }

    private void internalStartCountedTrip(int tripId, String vehicleId, int vehicleNumDoors, int startStopSequence, String countingType) {
        this.state.postValue(TripDetailsFragment.State.LOADING);

        RemoteRepository remoteRepository = RemoteRepository.getInstance();
        Trip trip = remoteRepository.getTripByTripId(tripId);

        if (trip != null) {
            if (Status.getBoolean(Status.STAY_IN_VEHICLE, false)) {
                String lastCountingType = Status.getString(Status.LAST_COUNTING_TYPE, null);
                if (lastCountingType != null) {
                    countingType = lastCountingType;
                }
            }

            FilesystemRepository filesystemRepository = FilesystemRepository.getInstance();
            CountedTrip countedTrip = null;

            try {
                countedTrip = filesystemRepository.startCountedTrip(trip, vehicleId, vehicleNumDoors, this.parseCountingType(countingType));
            } catch (RuntimeException e) {
                this.state.postValue(TripDetailsFragment.State.SYSTEM_ERROR);
                return;
            }

            if (Status.getBoolean(Status.STAY_IN_VEHICLE, false)) {
                if (countingType != null) {
                    Status.setString(Status.CURRENT_COUNTING_TYPE, countingType);
                }

                String passengerCountingEventJson = Status.getString(Status.LAST_PCE, null);
                if (passengerCountingEventJson != null) {
                    PassengerCountingEvent passengerCountingEvent = PassengerCountingEvent.deserialize(passengerCountingEventJson);
                    for (CountingSequence cs : passengerCountingEvent.getCountingSequences()) {
                        cs.setOut(0);

                        // see #57, PCEs with stayInVehicle flag should be re-started at the half of their duration + 1s
                        // this is done on CS level, because start and end timestamps are stored for each CS
                        Date startTimestamp = cs.getCountBeginTimestamp();
                        Date endTimestamp = cs.getCountEndTimestamp();

                        long midpoint = (startTimestamp.getTime() + endTimestamp.getTime()) / 2;
                        Date updatedStartDate = new Date(midpoint + 1000);
                        cs.setCountBeginTimestamp(updatedStartDate);
                    }

                    countedTrip.getCountedStopTimes().get(0).getPassengerCountingEvents().add(passengerCountingEvent);
                    filesystemRepository.updateCountedTrip(countedTrip);
                }

                Status.setBoolean(Status.STAY_IN_VEHICLE, false);
                Status.setString(Status.LAST_PCE, null);
                Status.setString(Status.LAST_VEHICLE_ID, null);
                Status.setInt(Status.LAST_VEHICLE_NUM_DOORS, -1);
                Status.setStringArray(Status.LAST_COUNTED_DOOR_IDS, new String[] {});
                Status.setString(Status.LAST_COUNTING_TYPE, null);
            }

            this.countedTrip.postValue(countedTrip);
            this.state.postValue(TripDetailsFragment.State.READY);

            Status.setString(Status.STATUS, Status.Values.COUNTING);
            Status.setInt(Status.CURRENT_TRIP_ID, tripId);
            Status.setInt(Status.CURRENT_START_STOP_SEQUENCE, startStopSequence);
            Status.setString(Status.CURRENT_VEHICLE_ID, vehicleId);
            Status.setInt(Status.CURRENT_VEHICLE_NUM_DOORS, vehicleNumDoors);
        } else {
            this.cancelCountedTrip();
        }
    }

    private CountingType parseCountingType(String countingType) {
        if (countingType == null) {
            return CountingType.UNSPECIFIED;
        }

        try {
            return CountingType.valueOf(countingType);
        } catch (IllegalArgumentException e) {
            return CountingType.UNSPECIFIED;
        }
    }
}