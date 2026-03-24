pipeline {
    agent any

    parameters {
        string(
            name: 'REPO_URL',
            defaultValue: 'https://github.com/Souvik3030/nodejs.git',
            description: 'Git repository URL to scan'
        )
    }

    stages {

        stage('Clone Repository') {
            steps {
                echo "Cloning repository: ${params.REPO_URL}"

                git branch: 'main',
                    url: "${params.REPO_URL}"
            }
        }

        stage('Detect Project Type') {
            steps {
                script {
                    if (fileExists('package.json')) {
                        echo "Node.js project detected"
                        env.PROJECT_TYPE = "node"
                    } else {
                        echo "Unknown project type"
                        env.PROJECT_TYPE = "unknown"
                    }
                }
            }
        }

        stage('Install Dependencies') {
            when {
                expression { env.PROJECT_TYPE == 'node' }
            }
            steps {
                echo "Installing npm dependencies"
                sh 'npm install || true'
            }
        }

        stage('Run Trivy Secret Scan') {
            steps {
                catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                    sh '''
                    echo "Running Trivy secret scan..."

                    trivy fs . \
                    --scanners secret \
                    --severity HIGH,CRITICAL \
                    --format table
                    '''
                }
            }
        }

        stage('Run Trivy Vulnerability Scan') {
            steps {
                catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                    sh '''
                    echo "Running Trivy vulnerability scan..."

                    trivy fs . \
                    --scanners vuln \
                    --severity HIGH,CRITICAL \
                    --format template \
                    --template "@/usr/local/share/trivy/templates/html.tpl" \
                    --output trivy-report.html
                    '''
                }
            }
        }

        stage('Publish Trivy Report') {
            steps {
                publishHTML([
                    allowMissing: false,
                    alwaysLinkToLastBuild: true,
                    keepAll: true,
                    reportDir: '.',
                    reportFiles: 'trivy-report.html',
                    reportName: 'Trivy Security Report'
                ])
            }
        }

    }

    post {
        always {
            echo "Trivy security scan completed."
        }

        success {
            echo "Pipeline finished successfully."
        }

        unstable {
            echo "Vulnerabilities detected."
        }

        failure {
            echo "Pipeline failed."
        }
    }
}