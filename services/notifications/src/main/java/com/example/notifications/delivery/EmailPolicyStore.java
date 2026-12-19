package com.example.notifications.delivery;

/** Reads the global email policy; operator changes are made by the delivery-policy command (T100). */
public interface EmailPolicyStore {

    EmailPolicy current();

    EmailPolicyHistory history();
}
