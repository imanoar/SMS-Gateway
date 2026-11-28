openapi: 3.1.0
info:
  title: Tukri SMS Engine
  version: 1.1.0
  description: Standalone Android SMS gateway with optional one-time manual recipient approval. All existing
    Android routes still use API v1.
servers:
  - url: /
    description: Origin serving this specification
  - url: https://sms.tukri.bd
    description: Standalone prototype
paths:
  /health:
    get:
      operationId: health
      summary: Check service health
      security: []
      responses:
        "200":
          description: Service is reachable.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Health"
        "403":
          $ref: "#/components/responses/Http403"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/pairing-codes:
    post:
      operationId: createPairingCode
      summary: Generate a pairing code
      security:
        - adminBearer: []
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/PairingCodeInput"
      responses:
        "200":
          description: Single-use code valid for five minutes.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/PairingCode"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
        "503":
          $ref: "#/components/responses/Http503"
  /api/v1/devices/pair:
    post:
      operationId: pairDevice
      summary: Pair an Android gateway
      security: []
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/PairInput"
      responses:
        "200":
          description: Paired device and one-time token.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Paired"
        "400":
          $ref: "#/components/responses/Http400"
        "403":
          $ref: "#/components/responses/Http403"
        "409":
          $ref: "#/components/responses/Http409"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
        "503":
          $ref: "#/components/responses/Http503"
  /api/v1/devices/heartbeat:
    post:
      operationId: heartbeat
      summary: Send a gateway heartbeat
      security:
        - deviceBearer: []
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/HeartbeatInput"
      responses:
        "200":
          description: Server time, current policy and gateway intervals.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Heartbeat"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/sms/send:
    post:
      operationId: sendSms
      summary: Queue an SMS
      description: Omitted recipientPolicy uses Strict Allowlist. To request a job-specific admin review, send mode
        real and recipientPolicy manual. Real SMS and Manual Test Approval must be enabled. The job remains
        queued and ineligible for claim until an admin approves. Manual receipts include recipientPolicy and
        recipientApproval. Legacy strict client response shapes are unchanged.
      security:
        - clientBearer: []
        - adminBearer: []
      parameters:
        - name: Idempotency-Key
          in: header
          required: true
          description: Keep the original value on retry. An identical normalized request yields the existing job.
          schema:
            type: string
            minLength: 1
            maxLength: 128
            pattern: ^[!-~]+$
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/SendInput"
      responses:
        "200":
          description: Existing job returned for an identical replay.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Receipt"
        "202":
          description: New job queued.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Receipt"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "409":
          $ref: "#/components/responses/Http409"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/devices/jobs/claim:
    post:
      operationId: claimSms
      summary: Claim or resume the next SMS job
      description: A lost claim response can be retried with the same device token. Each device has one active claim
        or submission.
      security:
        - deviceBearer: []
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/ClaimInput"
      responses:
        "200":
          description: Outstanding claim, new claim, or null.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Claim"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/devices/jobs/{jobId}/begin:
    post:
      operationId: beginSms
      summary: Authorize an SMS submission
      description: Replay the same attempt and arguments without extending the original authorization. Real sends
        require a selected SIM and a live authorization. For an approved manual job the first successful begin
        consumes its approval atomically.
      security:
        - deviceBearer: []
      parameters:
        - name: jobId
          in: path
          required: true
          schema:
            type: string
            format: uuid
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/BeginInput"
      responses:
        "200":
          description: Authorization valid through the returned deadline.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Authorized"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "409":
          $ref: "#/components/responses/Http409"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/devices/jobs/{jobId}/events:
    post:
      operationId: reportSmsEvent
      summary: Report an SMS outcome
      description: Supply cumulative per-attempt counts. On network failure, retry the same event ID and body.
      security:
        - deviceBearer: []
      parameters:
        - name: jobId
          in: path
          required: true
          schema:
            type: string
            format: uuid
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/EventInput"
      responses:
        "200":
          description: Persisted status and timestamp for this event ID.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/EventReceipt"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "409":
          $ref: "#/components/responses/Http409"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
        "503":
          $ref: "#/components/responses/Http503"
  /api/v1/sms/{jobId}:
    get:
      operationId: getSms
      summary: Read SMS status
      security:
        - clientBearer: []
        - adminBearer: []
      parameters:
        - name: jobId
          in: path
          required: true
          schema:
            type: string
            format: uuid
      responses:
        "200":
          description: Current masked job summary.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Job"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "404":
          $ref: "#/components/responses/Http404"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/stats:
    get:
      operationId: getStats
      summary: Read dispatch and gateway statistics
      security:
        - adminBearer: []
      responses:
        "200":
          description: Current prototype totals.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Stats"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/devices:
    get:
      operationId: getDevices
      summary: List registered gateways
      security:
        - adminBearer: []
      responses:
        "200":
          description: Up to 100 latest registered devices.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/DeviceList"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/jobs:
    get:
      operationId: getJobs
      summary: List SMS history
      security:
        - adminBearer: []
      parameters:
        - name: limit
          in: query
          schema:
            type: integer
            minimum: 1
            maximum: 100
            default: 30
        - name: offset
          in: query
          schema:
            type: integer
            minimum: 0
            maximum: 100000
            default: 0
        - name: status
          in: query
          schema:
            type: string
            enum:
              - queued
              - claimed
              - submitting
              - sent
              - delivered
              - simulated
              - failed
              - unknown
              - expired
              - cancelled
        - name: mode
          in: query
          schema:
            type: string
            enum:
              - simulate
              - real
        - name: approval
          in: query
          schema:
            type: string
            enum:
              - strict_allowlist
              - pending_approval
              - approved_once
              - blocked
              - consumed
            description: Recipient authorization state. This field does not replace the SMS job status.
        - name: search
          in: query
          schema:
            type: string
            maxLength: 64
            description: Search job ID, masked recipient, or gateway name.
      responses:
        "200":
          description: Masked job page.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/JobList"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "422":
          $ref: "#/components/responses/Http422"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/jobs/{jobId}/approval:
    get:
      operationId: reviewManualJob
      summary: Review exact payload of a manual test job
      description: This route exposes the full recipient and message only to the administrator, for manual jobs.
      security:
        - adminBearer: []
      parameters:
        - name: jobId
          in: path
          required: true
          schema:
            type: string
            format: uuid
      responses:
        "200":
          description: The normalized recipient and immutable message for administrator review.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/ApprovalDetail"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "404":
          $ref: "#/components/responses/Http404"
        "500":
          $ref: "#/components/responses/Http500"
    post:
      operationId: approveManualJob
      summary: Approve one real dispatch for a manual test job
      description: Use an empty JSON object. The Worker binds approval to the stored job ID, recipient, payload,
        mode, and original job expiry. No approval is added to the allowlist. Replays leave expiry and
        dispatch consumption unchanged.
      security:
        - adminBearer: []
      parameters:
        - name: jobId
          in: path
          required: true
          schema:
            type: string
            format: uuid
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/ApprovalInput"
      responses:
        "200":
          description: One-time approval created or an existing approval returned.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/ApprovalReceipt"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "404":
          $ref: "#/components/responses/Http404"
        "409":
          $ref: "#/components/responses/Http409"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/jobs/{jobId}/events:
    get:
      operationId: getJobTimeline
      summary: Read a job status timeline
      security:
        - adminBearer: []
      parameters:
        - name: jobId
          in: path
          required: true
          schema:
            type: string
            format: uuid
      responses:
        "200":
          description: Chronological server transitions and accepted device reports.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Timeline"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "404":
          $ref: "#/components/responses/Http404"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/settings:
    get:
      operationId: getSettings
      summary: Read gateway settings
      security:
        - adminBearer: []
      responses:
        "200":
          description: Current gateway policy.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Settings"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "500":
          $ref: "#/components/responses/Http500"
    patch:
      operationId: updateSettings
      summary: Update gateway settings
      description: Fields may be supplied independently. Providing allowedTestNumbers replaces the entire allowlist.
        Toggling Manual Test Approval does not edit the list.
      security:
        - adminBearer: []
      requestBody:
        required: true
        content:
          application/json:
            schema:
              $ref: "#/components/schemas/SettingsPatch"
      responses:
        "200":
          description: Updated gateway policy.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Settings"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "413":
          $ref: "#/components/responses/Http413"
        "415":
          $ref: "#/components/responses/Http415"
        "422":
          $ref: "#/components/responses/Http422"
        "429":
          $ref: "#/components/responses/Http429"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/devices/{deviceId}/revoke:
    post:
      operationId: revokeDevice
      summary: Revoke a gateway token
      security:
        - adminBearer: []
      parameters:
        - name: deviceId
          in: path
          required: true
          schema:
            type: string
            format: uuid
      responses:
        "200":
          description: Device token is revoked.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Revoked"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "404":
          $ref: "#/components/responses/Http404"
        "500":
          $ref: "#/components/responses/Http500"
  /api/v1/admin/jobs/{jobId}/cancel:
    post:
      operationId: cancelSms
      summary: Cancel a waiting job
      security:
        - adminBearer: []
      parameters:
        - name: jobId
          in: path
          required: true
          schema:
            type: string
            format: uuid
      responses:
        "200":
          description: Job is cancelled.
          content:
            application/json:
              schema:
                type: object
                additionalProperties: false
                required:
                  - ok
                  - data
                properties:
                  ok:
                    const: true
                  data:
                    $ref: "#/components/schemas/Cancelled"
        "400":
          $ref: "#/components/responses/Http400"
        "401":
          $ref: "#/components/responses/Http401"
        "403":
          $ref: "#/components/responses/Http403"
        "404":
          $ref: "#/components/responses/Http404"
        "409":
          $ref: "#/components/responses/Http409"
        "500":
          $ref: "#/components/responses/Http500"
components:
  securitySchemes:
    adminBearer:
      type: http
      scheme: bearer
      description: ADMIN_API_KEY
    clientBearer:
      type: http
      scheme: bearer
      description: CLIENT_API_KEY
    deviceBearer:
      type: http
      scheme: bearer
      description: Device token from pairing
  schemas:
    Error:
      type: object
      additionalProperties: false
      required:
        - ok
        - error
      properties:
        ok:
          const: false
        error:
          type: object
          additionalProperties: false
          required:
            - code
            - message
          properties:
            code:
              type: string
            message:
              type: string
    Health:
      type: object
      additionalProperties: false
      required:
        - service
        - environment
        - apiVersion
        - status
      properties:
        service:
          const: tukri-sms-engine
        environment:
          const: standalone-prototype
        apiVersion:
          const: "1"
        status:
          const: healthy
    PairingCodeInput:
      type: object
      additionalProperties: false
      required:
        - deviceName
      properties:
        deviceName:
          type: string
          minLength: 1
          maxLength: 64
    PairingCode:
      type: object
      additionalProperties: false
      required:
        - pairingCode
        - expiresAt
      properties:
        pairingCode:
          type: string
          pattern: ^[a-fA-F0-9]{16}$
        expiresAt:
          type: string
          format: date-time
    PairInput:
      type: object
      additionalProperties: false
      required:
        - pairingCode
        - deviceName
        - appVersion
      properties:
        pairingCode:
          type: string
          pattern: ^[a-fA-F0-9]{16}$
        deviceName:
          type: string
          minLength: 1
          maxLength: 64
        appVersion:
          type: string
          minLength: 1
          maxLength: 32
    Paired:
      type: object
      additionalProperties: false
      required:
        - deviceId
        - deviceToken
        - pollIntervalSeconds
        - heartbeatIntervalSeconds
      properties:
        deviceId:
          type: string
          format: uuid
        deviceToken:
          type: string
          pattern: ^[a-f0-9]{64}$
        pollIntervalSeconds:
          const: 10
        heartbeatIntervalSeconds:
          const: 30
    HeartbeatInput:
      type: object
      additionalProperties: false
      required:
        - appVersion
        - batteryLevel
        - smsPermission
        - ready
        - realArmed
        - simSlot
        - network
      properties:
        appVersion:
          type: string
          minLength: 1
          maxLength: 32
        batteryLevel:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 100
            - type: "null"
        smsPermission:
          type: boolean
        ready:
          type: boolean
        realArmed:
          type: boolean
        simSlot:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 8
            - type: "null"
        network:
          type: string
          minLength: 1
          maxLength: 32
    Heartbeat:
      type: object
      additionalProperties: false
      required:
        - serverTime
        - paused
        - realSmsEnabled
        - allowedTestNumbers
        - pollIntervalSeconds
        - heartbeatIntervalSeconds
      properties:
        serverTime:
          type: string
          format: date-time
        paused:
          type: boolean
        realSmsEnabled:
          type: boolean
        allowedTestNumbers:
          type: array
          items:
            type: string
            pattern: ^\+8801[3-9][0-9]{8}$
          maxItems: 25
        pollIntervalSeconds:
          const: 10
        heartbeatIntervalSeconds:
          const: 30
    SendInput:
      type: object
      additionalProperties: false
      required:
        - to
        - message
      properties:
        to:
          type: string
          minLength: 1
          maxLength: 32
          description: Bangladeshi mobile number in local or E.164 format.
        message:
          type: string
          minLength: 1
          maxLength: 480
          description: Preserved exactly as supplied. Empty and whitespace-only messages are rejected. Must fit three
            estimated SMS segments.
        mode:
          type: string
          enum:
            - simulate
            - real
          default: simulate
        recipientPolicy:
          type: string
          enum:
            - strict
            - manual
          description: Strict jobs use the stored allowlist. Manual jobs require an admin approval for the exact job.
          default: strict
      if:
        required:
          - recipientPolicy
        properties:
          recipientPolicy:
            const: manual
      then:
        required:
          - mode
        properties:
          mode:
            const: real
    Receipt:
      type: object
      additionalProperties: false
      required:
        - jobId
        - status
        - mode
        - createdAt
        - expiresAt
      properties:
        jobId:
          type: string
          format: uuid
        status:
          type: string
          enum:
            - queued
            - claimed
            - submitting
            - sent
            - delivered
            - simulated
            - failed
            - unknown
            - expired
            - cancelled
        mode:
          type: string
          enum:
            - simulate
            - real
        createdAt:
          type: string
          format: date-time
        expiresAt:
          type: string
          format: date-time
        recipientPolicy:
          type: string
          enum:
            - strict
            - manual
          description: Strict jobs use the stored allowlist. Manual jobs require an admin approval for the exact job.
        recipientApproval:
          type: string
          enum:
            - strict_allowlist
            - pending_approval
            - approved_once
            - blocked
            - consumed
          description: Recipient authorization state. This field does not replace the SMS job status.
    ApprovalInput:
      type: object
      additionalProperties: false
      properties: {}
    ApprovalReceipt:
      type: object
      additionalProperties: false
      required:
        - jobId
        - recipientPolicy
        - recipientApproval
        - expiresAt
        - approvedAt
        - consumedAt
      properties:
        jobId:
          type: string
          format: uuid
        recipientPolicy:
          const: manual
        recipientApproval:
          type: string
          enum:
            - strict_allowlist
            - pending_approval
            - approved_once
            - blocked
            - consumed
          description: Recipient authorization state. This field does not replace the SMS job status.
        expiresAt:
          type: string
          format: date-time
        approvedAt:
          anyOf:
            - type: string
              format: date-time
            - type: "null"
        consumedAt:
          anyOf:
            - type: string
              format: date-time
            - type: "null"
    ApprovalDetail:
      type: object
      additionalProperties: false
      required:
        - jobId
        - recipientPolicy
        - recipientApproval
        - expiresAt
        - approvedAt
        - consumedAt
        - to
        - message
        - mode
      properties:
        jobId:
          type: string
          format: uuid
        recipientPolicy:
          const: manual
        recipientApproval:
          type: string
          enum:
            - strict_allowlist
            - pending_approval
            - approved_once
            - blocked
            - consumed
          description: Recipient authorization state. This field does not replace the SMS job status.
        expiresAt:
          type: string
          format: date-time
        approvedAt:
          anyOf:
            - type: string
              format: date-time
            - type: "null"
        consumedAt:
          anyOf:
            - type: string
              format: date-time
            - type: "null"
        to:
          type: string
          pattern: ^\+8801[3-9][0-9]{8}$
        message:
          type: string
        mode:
          const: real
    ClaimInput:
      type: object
      additionalProperties: false
      properties: {}
    Claim:
      type: object
      additionalProperties: false
      required:
        - job
      properties:
        job:
          anyOf:
            - type: object
              additionalProperties: false
              required:
                - jobId
                - attemptId
                - to
                - message
                - mode
                - expiresAt
                - leaseExpiresAt
              properties:
                jobId:
                  type: string
                  format: uuid
                attemptId:
                  type: string
                  format: uuid
                to:
                  type: string
                  pattern: ^\+8801[3-9][0-9]{8}$
                message:
                  type: string
                mode:
                  type: string
                  enum:
                    - simulate
                    - real
                expiresAt:
                  type: string
                  format: date-time
                leaseExpiresAt:
                  type: string
                  format: date-time
            - type: "null"
    BeginInput:
      type: object
      additionalProperties: false
      required:
        - attemptId
        - segmentCount
        - simSlot
      properties:
        attemptId:
          type: string
          format: uuid
        segmentCount:
          type: integer
          minimum: 1
          maximum: 3
        simSlot:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 8
            - type: "null"
    Authorized:
      type: object
      additionalProperties: false
      required:
        - jobId
        - attemptId
        - status
        - authorizedUntil
      properties:
        jobId:
          type: string
          format: uuid
        attemptId:
          type: string
          format: uuid
        status:
          const: submitting
        authorizedUntil:
          type: string
          format: date-time
    EventInput:
      type: object
      additionalProperties: false
      required:
        - attemptId
        - eventId
        - status
        - sentParts
        - deliveredParts
        - failedParts
        - errorCode
      properties:
        attemptId:
          type: string
          format: uuid
        eventId:
          type: string
          format: uuid
        status:
          type: string
          enum:
            - simulated
            - sent
            - delivered
            - failed
            - unknown
        sentParts:
          type: integer
          minimum: 0
          maximum: 3
        deliveredParts:
          type: integer
          minimum: 0
          maximum: 3
        failedParts:
          type: integer
          minimum: 0
          maximum: 3
        errorCode:
          anyOf:
            - type: string
              pattern: ^[A-Za-z][A-Za-z_0-9.\-]{0,63}$
            - type: "null"
    EventReceipt:
      type: object
      additionalProperties: false
      required:
        - jobId
        - status
        - updatedAt
      properties:
        jobId:
          type: string
          format: uuid
        status:
          type: string
          enum:
            - queued
            - claimed
            - submitting
            - sent
            - delivered
            - simulated
            - failed
            - unknown
            - expired
            - cancelled
        updatedAt:
          type: string
          format: date-time
    Job:
      type: object
      additionalProperties: false
      required:
        - jobId
        - status
        - mode
        - createdAt
        - expiresAt
        - to
        - deviceId
        - segmentCount
        - updatedAt
        - errorCode
        - delivery
      properties:
        jobId:
          type: string
          format: uuid
        status:
          type: string
          enum:
            - queued
            - claimed
            - submitting
            - sent
            - delivered
            - simulated
            - failed
            - unknown
            - expired
            - cancelled
        mode:
          type: string
          enum:
            - simulate
            - real
        createdAt:
          type: string
          format: date-time
        expiresAt:
          type: string
          format: date-time
        recipientPolicy:
          type: string
          enum:
            - strict
            - manual
          description: Strict jobs use the stored allowlist. Manual jobs require an admin approval for the exact job.
        recipientApproval:
          type: string
          enum:
            - strict_allowlist
            - pending_approval
            - approved_once
            - blocked
            - consumed
          description: Recipient authorization state. This field does not replace the SMS job status.
        to:
          type: string
          description: Masked recipient, such as +88017••••••00.
        deviceId:
          anyOf:
            - type: string
              format: uuid
            - type: "null"
        deviceName:
          anyOf:
            - type: string
              minLength: 1
              maxLength: 64
            - type: "null"
        segmentCount:
          anyOf:
            - type: integer
              minimum: 1
              maximum: 3
            - type: "null"
        updatedAt:
          type: string
          format: date-time
        errorCode:
          anyOf:
            - type: string
              pattern: ^[A-Za-z][A-Za-z_0-9.\-]{0,63}$
            - type: "null"
        delivery:
          type: object
          additionalProperties: false
          required:
            - sentParts
            - deliveredParts
            - failedParts
            - sentAt
            - deliveredAt
          properties:
            sentParts:
              type: integer
              minimum: 0
              maximum: 3
            deliveredParts:
              type: integer
              minimum: 0
              maximum: 3
            failedParts:
              type: integer
              minimum: 0
              maximum: 3
            sentAt:
              anyOf:
                - type: string
                  format: date-time
                - type: "null"
            deliveredAt:
              anyOf:
                - type: string
                  format: date-time
                - type: "null"
    Device:
      type: object
      additionalProperties: false
      required:
        - deviceId
        - deviceName
        - appVersion
        - createdAt
        - lastHeartbeatAt
        - online
        - batteryLevel
        - smsPermission
        - ready
        - realArmed
        - simSlot
        - network
        - revokedAt
      properties:
        deviceId:
          type: string
          format: uuid
        deviceName:
          type: string
          minLength: 1
          maxLength: 64
        appVersion:
          type: string
          minLength: 1
          maxLength: 32
        createdAt:
          type: string
          format: date-time
        lastHeartbeatAt:
          anyOf:
            - type: string
              format: date-time
            - type: "null"
        online:
          type: boolean
        batteryLevel:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 100
            - type: "null"
        smsPermission:
          type: boolean
        ready:
          type: boolean
        realArmed:
          type: boolean
        simSlot:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 8
            - type: "null"
        network:
          anyOf:
            - type: string
            - type: "null"
        revokedAt:
          anyOf:
            - type: string
              format: date-time
            - type: "null"
    TimelineEvent:
      type: object
      additionalProperties: false
      required:
        - eventId
        - attemptId
        - status
        - reportedStatus
        - updatedAt
        - errorCode
        - sentParts
        - deliveredParts
        - failedParts
      properties:
        eventId:
          type: string
          format: uuid
        attemptId:
          anyOf:
            - type: string
              format: uuid
            - type: "null"
        status:
          type: string
          enum:
            - queued
            - claimed
            - submitting
            - sent
            - delivered
            - simulated
            - failed
            - unknown
            - expired
            - cancelled
        reportedStatus:
          anyOf:
            - type: string
              enum:
                - simulated
                - sent
                - delivered
                - failed
                - unknown
            - type: "null"
        updatedAt:
          type: string
          format: date-time
        errorCode:
          anyOf:
            - type: string
              pattern: ^[A-Za-z][A-Za-z_0-9.\-]{0,63}$
            - type: "null"
        sentParts:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 3
            - type: "null"
        deliveredParts:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 3
            - type: "null"
        failedParts:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 3
            - type: "null"
    Stats:
      type: object
      additionalProperties: false
      required:
        - total
        - jobs
        - devices
        - paused
        - realSmsEnabled
        - realDispatchesToday
        - dailyRealLimit
      properties:
        total:
          type: integer
          minimum: 0
        jobs:
          type: object
          additionalProperties: false
          required:
            - queued
            - claimed
            - submitting
            - sent
            - delivered
            - simulated
            - failed
            - unknown
            - expired
            - cancelled
          properties:
            queued:
              type: integer
              minimum: 0
            claimed:
              type: integer
              minimum: 0
            submitting:
              type: integer
              minimum: 0
            sent:
              type: integer
              minimum: 0
            delivered:
              type: integer
              minimum: 0
            simulated:
              type: integer
              minimum: 0
            failed:
              type: integer
              minimum: 0
            unknown:
              type: integer
              minimum: 0
            expired:
              type: integer
              minimum: 0
            cancelled:
              type: integer
              minimum: 0
        devices:
          type: object
          additionalProperties: false
          required:
            - online
            - offline
            - revoked
          properties:
            online:
              type: integer
              minimum: 0
            offline:
              type: integer
              minimum: 0
            revoked:
              type: integer
              minimum: 0
        paused:
          type: boolean
        realSmsEnabled:
          type: boolean
        realDispatchesToday:
          type: integer
          minimum: 0
          maximum: 10
        dailyRealLimit:
          const: 10
    Settings:
      type: object
      additionalProperties: false
      required:
        - paused
        - realSmsEnabled
        - allowedTestNumbers
        - manualTestApprovalEnabled
      properties:
        paused:
          type: boolean
        realSmsEnabled:
          type: boolean
        allowedTestNumbers:
          type: array
          items:
            type: string
            pattern: ^\+8801[3-9][0-9]{8}$
          maxItems: 25
        manualTestApprovalEnabled:
          type: boolean
          default: false
          description: Enables job-specific manual approvals. Strict Allowlist remains the default submission policy.
    SettingsPatch:
      type: object
      additionalProperties: false
      properties:
        paused:
          type: boolean
        realSmsEnabled:
          type: boolean
        allowedTestNumbers:
          type: array
          items:
            type: string
            minLength: 1
            maxLength: 32
            description: Bangladeshi mobile number in local or E.164 format.
          maxItems: 25
        manualTestApprovalEnabled:
          type: boolean
      minProperties: 1
    DeviceList:
      type: object
      additionalProperties: false
      required:
        - devices
      properties:
        devices:
          type: array
          items:
            $ref: "#/components/schemas/Device"
    JobList:
      type: object
      additionalProperties: false
      required:
        - jobs
        - nextOffset
      properties:
        jobs:
          type: array
          items:
            $ref: "#/components/schemas/Job"
        nextOffset:
          anyOf:
            - type: integer
              minimum: 0
              maximum: 100000
            - type: "null"
    Timeline:
      type: object
      additionalProperties: false
      required:
        - events
      properties:
        events:
          type: array
          items:
            $ref: "#/components/schemas/TimelineEvent"
    Revoked:
      type: object
      additionalProperties: false
      required:
        - deviceId
        - revokedAt
      properties:
        deviceId:
          type: string
          format: uuid
        revokedAt:
          type: string
          format: date-time
    Cancelled:
      type: object
      additionalProperties: false
      required:
        - jobId
        - status
        - updatedAt
      properties:
        jobId:
          type: string
          format: uuid
        status:
          const: cancelled
        updatedAt:
          type: string
          format: date-time
  responses:
    Http400:
      description: Malformed JSON, missing or invalid idempotency key, or malformed UUID.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http401:
      description: Missing, invalid, or revoked bearer credential.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http403:
      description: Role, origin, HTTPS, real SMS, pause, or gateway safety restriction.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http404:
      description: Endpoint or visible resource was not found.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http409:
      description: Pairing, ownership, state transition, or idempotency conflict.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http413:
      description: JSON body exceeds 8 KiB.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http415:
      description: Expected application/json.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http422:
      description: Invalid input or device evidence.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http429:
      description: Rate limit or UTC-day real authorization budget reached.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
      headers:
        Retry-After:
          schema:
            type: integer
            minimum: 1
          description: Seconds to wait before trying again.
    Http500:
      description: Internal service failure.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
    Http503:
      description: Operation temporarily unavailable. Retry with the original identifier when applicable.
      content:
        application/json:
          schema:
            $ref: "#/components/schemas/Error"
