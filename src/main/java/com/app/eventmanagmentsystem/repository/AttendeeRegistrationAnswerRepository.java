package com.app.eventmanagmentsystem.repository;

import com.app.eventmanagmentsystem.model.AttendeeRegistrationAnswer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.UUID;

@Repository
public interface AttendeeRegistrationAnswerRepository extends JpaRepository<AttendeeRegistrationAnswer, UUID> {

    List<AttendeeRegistrationAnswer> findByPassId(UUID passId);

    List<AttendeeRegistrationAnswer> findByAttendeeId(UUID attendeeId);

    @Query("SELECT a FROM AttendeeRegistrationAnswer a LEFT JOIN FETCH a.formVersion WHERE a.pass.id = :passId")
    List<AttendeeRegistrationAnswer> findByPassIdWithFormVersion(@Param("passId") UUID passId);

    @Query("SELECT a FROM AttendeeRegistrationAnswer a LEFT JOIN FETCH a.formVersion WHERE a.pass.id IN :passIds")
    List<AttendeeRegistrationAnswer> findByPassIdIn(@Param("passIds") List<UUID> passIds);

    @Query("SELECT a FROM AttendeeRegistrationAnswer a LEFT JOIN FETCH a.formVersion WHERE a.attendee.id = :attendeeId")
    List<AttendeeRegistrationAnswer> findByAttendeeIdWithFormVersion(@Param("attendeeId") UUID attendeeId);

    @Query("SELECT a FROM AttendeeRegistrationAnswer a LEFT JOIN FETCH a.formVersion WHERE a.attendee.id IN :attendeeIds")
    List<AttendeeRegistrationAnswer> findByAttendeeIdIn(@Param("attendeeIds") List<UUID> attendeeIds);

    void deleteByPassId(UUID passId);
}
