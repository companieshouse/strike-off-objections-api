package uk.gov.companieshouse.api.strikeoffobjections.processor;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import uk.gov.companieshouse.api.model.company.CompanyProfileApi;
import uk.gov.companieshouse.api.strikeoffobjections.common.ApiLogger;
import uk.gov.companieshouse.api.strikeoffobjections.common.LogConstants;
import uk.gov.companieshouse.api.strikeoffobjections.config.EmailProperties;
import uk.gov.companieshouse.api.strikeoffobjections.exception.InvalidObjectionStatusException;
import uk.gov.companieshouse.api.strikeoffobjections.model.entity.Objection;
import uk.gov.companieshouse.api.strikeoffobjections.model.entity.ObjectionStatus;
import uk.gov.companieshouse.api.strikeoffobjections.repository.ObjectionRepository;
import uk.gov.companieshouse.api.strikeoffobjections.service.IChipsService;
import uk.gov.companieshouse.api.strikeoffobjections.service.ICompanyProfileService;
import uk.gov.companieshouse.api.strikeoffobjections.service.IEmailService;
import uk.gov.companieshouse.service.ServiceException;

/**
 * Processes an Objection
 * <p>
 * Will only process Objection if status = SUBMITTED
 * Calls Chips to place stop against company
 * Sends dissolution team email (only if FEATURE_FLAG_SEND_DISSOLUTION_TEAM_EMAIL is true) and customer email
 */
@Component
public class ObjectionProcessor {

    private static final String INVALID_START_STATUS_MSG =
            "Objection %s has status %s. Cannot process unless status = SUBMITTED";
    private static final String LOG_OBJECTION_ID_KEY = LogConstants.OBJECTION_ID.getValue();

    private IEmailService emailService;
    private ICompanyProfileService companyProfileService;
    private IChipsService chipsService;
    private ApiLogger apiLogger;
    private ObjectionRepository objectionRepository;
    private EmailProperties emailProperties;

    @Autowired
    public ObjectionProcessor(
            IEmailService emailService,
            ICompanyProfileService companyProfileService,
            IChipsService chipsService,
            ApiLogger apiLogger,
            ObjectionRepository objectionRepository,
            EmailProperties emailProperties) {
        this.emailService = emailService;
        this.companyProfileService = companyProfileService;
        this.chipsService = chipsService;
        this.apiLogger = apiLogger;
        this.objectionRepository = objectionRepository;
        this.emailProperties = emailProperties;
    }

    /**
     * Process the specified Objection
     * Only processes if status is SUBMITTED
     *
     * @param objection     the objection to process
     * @param httpRequestId http request id used for logging
     * @throws InvalidObjectionStatusException if the Objection is not currently in status SUBMITTED when this is called
     */
    public void process(Objection objection, String httpRequestId)
            throws InvalidObjectionStatusException, ServiceException {

        if (objection == null) {
            throw new IllegalArgumentException(
                    "Objection arg missing from ObjectionProcessor.process(Objection, String)");
        }
        if (httpRequestId == null) {
            throw new IllegalArgumentException(
                    "httpRequestId arg missing from ObjectionProcessor.process(Objection, String)");
        }

        Map<String, Object> logMap = new HashMap<>();
        logMap.put(LOG_OBJECTION_ID_KEY, objection.getId());
        logMap.put(LogConstants.COMPANY_NUMBER.getValue(), objection.getCompanyNumber());
        logMap.put(LogConstants.OBJECTION_STATUS.getValue(), objection.getStatus() == null ? "null" : objection.getStatus().name());
        apiLogger.infoContext(httpRequestId, "Starting objection processing", logMap);
        validateObjectionStatus(objection, httpRequestId);
        apiLogger.debugContext(httpRequestId, "validateObjectionStatus completed", Map.of(LOG_OBJECTION_ID_KEY, objection.getId()));
        validateObjectionData(objection, httpRequestId);
        apiLogger.debugContext(httpRequestId, "validateObjectionData completed", Map.of(LOG_OBJECTION_ID_KEY, objection.getId()));
        // Fetch company profile
        CompanyProfileApi companyProfile = this.companyProfileService.getCompanyProfile(objection.getCompanyNumber(), httpRequestId);
        apiLogger.debugContext(httpRequestId, "fetched company profile", Map.of(
            LOG_OBJECTION_ID_KEY, objection.getId(),
            LogConstants.COMPANY_NUMBER.getValue(), objection.getCompanyNumber()));
        sendObjectionToChips(objection, httpRequestId);
        apiLogger.debugContext(httpRequestId, "sendObjectionToChips completed", Map.of(LOG_OBJECTION_ID_KEY, objection.getId()));
        if (emailProperties.isSendDissolutionTeamEmail()) {
            sendInternalEmail(objection, companyProfile, httpRequestId);
            apiLogger.debugContext(httpRequestId, "sendInternalEmail completed", Map.of(LOG_OBJECTION_ID_KEY, objection.getId()));
        } else {
            apiLogger.debugContext(httpRequestId, "Dissolution team email disabled by feature flag; skipping",
                    Map.of(LOG_OBJECTION_ID_KEY, objection.getId()));
        }
        // Send customer email
        sendExternalEmail(objection, companyProfile, httpRequestId);
        apiLogger.debugContext(httpRequestId, "sendExternalEmail completed", Map.of(LOG_OBJECTION_ID_KEY, objection.getId()));
        // Update status to PROCESSED
        updateObjectionStatus(objection, httpRequestId, ObjectionStatus.PROCESSED);
        apiLogger.infoContext(httpRequestId, "Objection processed successfully", Map.of(
            LOG_OBJECTION_ID_KEY, objection.getId()));

    }

    private void validateObjectionStatus(Objection objection, String httpRequestId)
            throws InvalidObjectionStatusException {

        // if status not SUBMITTED, throw exception
        if (objection != null && ObjectionStatus.SUBMITTED != objection.getStatus()) {
            InvalidObjectionStatusException statusException = new InvalidObjectionStatusException(
                    String.format(INVALID_START_STATUS_MSG, objection.getId(), objection.getStatus()));

            Map<String, Object> logMap = new HashMap<>();
            logMap.put(LOG_OBJECTION_ID_KEY, objection.getId());
            apiLogger.errorContext(httpRequestId, statusException.getMessage(), statusException, logMap);

            throw statusException;
        }
    }

    private void validateObjectionData(Objection objection, String httpRequestId) throws ServiceException {
        if (objection.isDataEnteredByUserIncomplete()) {
            ServiceException serviceException = new ServiceException("Objection data entered by user is not complete");
            Map<String, Object> logMap = new HashMap<>();
            logMap.put(LOG_OBJECTION_ID_KEY, objection.getId());
            apiLogger.errorContext(httpRequestId, serviceException.getMessage(), serviceException, logMap);

            updateObjectionStatus(objection, httpRequestId, ObjectionStatus.ERROR_DATA_INCOMPLETE);
            throw serviceException;
        }
    }

    private void sendObjectionToChips(Objection objection, String httpRequestId) throws ServiceException {
        try {
            chipsService.sendObjection(httpRequestId, objection);
        } catch (Exception e) {
            Map<String, Object> logMap = new HashMap<>();
            logMap.put(LOG_OBJECTION_ID_KEY, objection.getId());
            apiLogger.errorContext(httpRequestId, "Error sending objection to CHIPS", e, logMap);

            updateObjectionStatus(objection, httpRequestId, ObjectionStatus.ERROR_CHIPS);
            throw e;
        }
    }

    private void sendInternalEmail(Objection objection, CompanyProfileApi companyProfile,
                                   String httpRequestId) throws ServiceException {
        try {
            emailService.sendObjectionSubmittedDissolutionTeamEmail(companyProfile.getCompanyName(), companyProfile.getJurisdiction(), objection, httpRequestId);
        } catch (Exception e) {
            Map<String, Object> logMap = new HashMap<>();
            logMap.put(LOG_OBJECTION_ID_KEY, objection.getId());
            apiLogger.errorContext(httpRequestId, "Error sending dissolution team email", e,
                    logMap);

            updateObjectionStatus(objection, httpRequestId, ObjectionStatus.ERROR_INTERNAL_EMAIL);
            throw e;
        }
    }

    private void sendExternalEmail(Objection objection, CompanyProfileApi companyProfile,
                                   String httpRequestId) throws ServiceException {
        try {
            emailService.sendObjectionSubmittedCustomerEmail(objection, companyProfile.getCompanyName(), httpRequestId);
        } catch (Exception e) {
            Map<String, Object> logMap = new HashMap<>();
            logMap.put(LOG_OBJECTION_ID_KEY, objection.getId());
            apiLogger.errorContext(httpRequestId, "Error sending customer email", e, logMap);

            updateObjectionStatus(objection, httpRequestId, ObjectionStatus.ERROR_EXTERNAL_EMAIL);
            throw e;
        }
    }

    private void updateObjectionStatus(Objection objection, String requestId, ObjectionStatus newStatus) {
        objection.setStatus(newStatus);
        objection.setHttpRequestId(requestId);
        objection.setStatusChangedOn(LocalDateTime.now());

        objectionRepository.save(objection);
    }
}
