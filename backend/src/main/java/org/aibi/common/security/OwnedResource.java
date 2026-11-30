package org.aibi.common.security;

/** A resource with an owner, checked by {@link OwnershipGuard} (PRD US-07). */
public interface OwnedResource {

    long ownerId();
}
