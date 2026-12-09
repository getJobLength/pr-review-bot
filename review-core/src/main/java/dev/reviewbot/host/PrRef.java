package dev.reviewbot.host;

/**
 * Identifies a pull request on any platform: Bitbucket workspace or GitHub owner, repository slug/name, and number.
 */
public record PrRef(String owner, String repo, long number) {

    public String key() {
        return owner + "/" + repo + "#" + number;
    }

    @Override
    public String toString() {
        return key();
    }
}
