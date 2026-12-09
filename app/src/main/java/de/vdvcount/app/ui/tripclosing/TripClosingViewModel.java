package de.vdvcount.app.ui.tripclosing;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import java.util.Date;

import de.vdvcount.app.common.Status;
import de.vdvcount.app.filesystem.FilesystemRepository;
import de.vdvcount.app.model.CountedStopTime;
import de.vdvcount.app.model.CountedTrip;
import de.vdvcount.app.model.CountingSequence;
import de.vdvcount.app.model.PassengerCountingEvent;
import de.vdvcount.app.remote.RemoteRepository;

public class TripClosingViewModel extends ViewModel {

    private MutableLiveData<TripClosingFragment.State> state;

    public TripClosingViewModel() {
        this.state = new MutableLiveData<>(TripClosingFragment.State.READY);
    }

    public LiveData<TripClosingFragment.State> getState() {
        return this.state;
    }

    public void closeCountedTrip(boolean stayInVehicle, String countingType) {
        Runnable runnable = () -> {
            this.state.postValue(TripClosingFragment.State.LOADING);

            FilesystemRepository filesystemRepository = FilesystemRepository.getInstance();
            CountedTrip countedTrip = null;

            try {
                countedTrip = filesystemRepository.loadCountedTrip();
            } catch (RuntimeException e) {
                this.state.postValue(TripClosingFragment.State.SYSTEM_ERROR);
                return;
            }

            if (stayInVehicle) {
                PassengerCountingEvent passengerCountingEvent = countedTrip.getLastPce();
                Status.setString(Status.LAST_PCE, passengerCountingEvent != null ? passengerCountingEvent.serialize() : null);

                if (passengerCountingEvent != null) {
                    for (CountingSequence cs : passengerCountingEvent.getCountingSequences()) {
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
            }

            RemoteRepository remoteRepository = RemoteRepository.getInstance();
            if (remoteRepository.postResults(countedTrip)) {
                filesystemRepository.closeCountedTrip();

                this.state.postValue(TripClosingFragment.State.DONE);

                Status.setString(Status.STATUS, Status.Values.READY);
                Status.setInt(Status.CURRENT_TRIP_ID, -1);
                Status.setInt(Status.CURRENT_START_STOP_SEQUENCE, -1);
                Status.setString(Status.CURRENT_VEHICLE_ID, "");
                Status.setInt(Status.CURRENT_VEHICLE_NUM_DOORS, -1);
                Status.setString(Status.CURRENT_COUNTING_TYPE, null);

                if (stayInVehicle) {
                    String[] countedDoorIds = Status.getStringArray(Status.CURRENT_COUNTED_DOOR_IDS, new String[] {});

                    Status.setString(Status.LAST_VEHICLE_ID, countedTrip.getVehicleId());
                    Status.setInt(Status.LAST_VEHICLE_NUM_DOORS, countedTrip.getVehicleNumDoors());
                    Status.setStringArray(Status.LAST_COUNTED_DOOR_IDS, countedDoorIds);
                    Status.setString(Status.LAST_COUNTING_TYPE, countingType);
                    Status.setBoolean(Status.STAY_IN_VEHICLE, true);
                }
            } else {
                this.state.postValue(TripClosingFragment.State.ERROR);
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
}